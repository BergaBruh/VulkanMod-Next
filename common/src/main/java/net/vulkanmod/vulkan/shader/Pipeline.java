package net.vulkanmod.vulkan.shader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.util.GsonHelper;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.memory.UniformBuffer;
import net.vulkanmod.vulkan.shader.SPIRVUtils.SPIRV;
import net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.shader.layout.AlignedStruct;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.gl.GlSampler;
import org.apache.commons.lang3.Validate;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.*;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.compileShader;
import static net.vulkanmod.vulkan.shader.SPIRVUtils.compileShaderAbsoluteFile;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public abstract class Pipeline {

    private static final VkDevice DEVICE = Vulkan.getVkDevice();
    private static final java.nio.file.Path CACHE_PATH = java.nio.file.Path.of("config", "vulkanmod_pipeline_cache.bin");
    protected static final long PIPELINE_CACHE = createPipelineCache();
    public static final List<Pipeline> PIPELINES = new LinkedList<>();

    private static long createPipelineCache() {
        try (MemoryStack stack = stackPush()) {
            VkPipelineCacheCreateInfo cacheCreateInfo = VkPipelineCacheCreateInfo.calloc(stack);
            cacheCreateInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);

            ByteBuffer initialData = null;
            if (java.nio.file.Files.exists(CACHE_PATH)) {
                try {
                    byte[] bytes = java.nio.file.Files.readAllBytes(CACHE_PATH);
                    if (bytes.length > 0) {
                        initialData = MemoryUtil.memAlloc(bytes.length);
                        initialData.put(bytes);
                        initialData.flip();

                        cacheCreateInfo.pInitialData(initialData);
                    }
                } catch (Exception e) {
                    System.err.println("[VulkanMod] Failed to load pipeline cache: " + e.getMessage());
                }
            }

            LongBuffer pPipelineCache = stack.mallocLong(1);
            int result = vkCreatePipelineCache(DEVICE, cacheCreateInfo, null, pPipelineCache);

            if (initialData != null) {
                MemoryUtil.memFree(initialData);
            }

            if (result != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline cache. Result: " + result);
            }

            return pPipelineCache.get(0);
        }
    }

    public static void destroyPipelineCache() {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pDataSize = stack.mallocPointer(1);
            int result = vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pDataSize, null);

            if (result == VK_SUCCESS && pDataSize.get(0) > 0) {
                long dataSize = pDataSize.get(0);
                ByteBuffer dataBuffer = MemoryUtil.memAlloc((int) dataSize);

                result = vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pDataSize, dataBuffer);
                if (result == VK_SUCCESS) {
                    byte[] bytes = new byte[(int) dataSize];
                    dataBuffer.get(bytes);

                    try {
                        if (!java.nio.file.Files.exists(CACHE_PATH.getParent())) {
                            java.nio.file.Files.createDirectories(CACHE_PATH.getParent());
                        }
                        java.nio.file.Files.write(CACHE_PATH, bytes);
                    } catch (Exception e) {
                        System.err.println("[VulkanMod] Failed to write pipeline cache: " + e.getMessage());
                    }
                }
                MemoryUtil.memFree(dataBuffer);
            }
        } catch (Exception e) {
            System.err.println("[VulkanMod] Error destroying pipeline cache: " + e.getMessage());
        }

        vkDestroyPipelineCache(DEVICE, PIPELINE_CACHE, null);
    }

    public static void recreateDescriptorSets(int frames) {
        List<Pipeline> pipelines = new ArrayList<>(PIPELINES);
        DescriptorSets[][] previous = new DescriptorSets[pipelines.size()][];


        DescriptorSets[][] replacements = DescriptorResources.createFrames(pipelines.size(), DescriptorSets[][]::new,
                index -> pipelines.get(index).buildDescriptorSets(frames),
                sets -> DescriptorResources.closeFrames(sets, DescriptorSets::cleanUp));
        for (int i = 0; i < pipelines.size(); i++) {
            Pipeline pipeline = pipelines.get(i);
            previous[i] = pipeline.descriptorSets;
            pipeline.descriptorSets = replacements[i];
        }
        DescriptorResources.closeFrames(previous,
                sets -> DescriptorResources.closeFrames(sets, DescriptorSets::cleanUp));
    }

    public final String name;

    protected long descriptorSetLayout;
    protected long pipelineLayout;

    protected DescriptorSets[] descriptorSets;
    protected List<UBO> buffers;
    protected ManualUBO manualUBO;
    protected List<ImageDescriptor> imageDescriptors;
    protected PushConstants pushConstants;
    private static final StorageBuffer[] NO_STORAGE_BUFFERS = {};
    protected List<StorageBinding> storageBindings = List.of();
    private boolean usedInFrame;

    public boolean markUsedInFrame() {
        if (this.usedInFrame) {
            return false;
        }
        this.usedInFrame = true;
        return true;
    }

    public void clearUsedInFrame() {
        this.usedInFrame = false;
    }

    public boolean isUsedInFrame() {
        return this.usedInFrame;
    }

    record StorageBinding(int binding, int stages) {
        static void validateBuffers(List<StorageBinding> bindings, StorageBuffer[] buffers) {
            if (bindings.size() != buffers.length) {
                throw new IllegalArgumentException("Expected " + bindings.size() + " storage buffers, got " + buffers.length);
            }
            for (int i = 0; i < buffers.length; i++) {
                if (buffers[i] == null) {
                    throw new IllegalArgumentException("Missing storage buffer at binding " + bindings.get(i).binding());
                }
            }
        }
    }

    private int descriptorCount() {
        return buffers.size() + imageDescriptors.size() + storageBindings.size();
    }

    public List<UBO> getBuffers() {
        return buffers;
    }

    public Pipeline(String name) {
        this.name = name;
    }

    protected void createDescriptorSetLayout() {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(descriptorCount(), stack);
            int i = 0;

            for (UBO ubo : this.buffers) {
                VkDescriptorSetLayoutBinding uboLayoutBinding = bindings.get(i++);
                uboLayoutBinding.binding(ubo.getBinding());
                uboLayoutBinding.descriptorCount(1);
                uboLayoutBinding.descriptorType(ubo.getType());
                uboLayoutBinding.pImmutableSamplers(null);
                uboLayoutBinding.stageFlags(ubo.getStages());
            }

            for (ImageDescriptor imageDescriptor : this.imageDescriptors) {
                VkDescriptorSetLayoutBinding samplerLayoutBinding = bindings.get(i++);
                samplerLayoutBinding.binding(imageDescriptor.getBinding());
                samplerLayoutBinding.descriptorCount(1);
                samplerLayoutBinding.descriptorType(imageDescriptor.getType());
                samplerLayoutBinding.pImmutableSamplers(null);
                samplerLayoutBinding.stageFlags(imageDescriptor.getStages());
            }

            for (StorageBinding binding : storageBindings) {
                bindings.get(i++).binding(binding.binding()).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).stageFlags(binding.stages());
            }

            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack);
            layoutInfo.sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO);
            layoutInfo.pBindings(bindings);

            LongBuffer pDescriptorSetLayout = stack.mallocLong(1);

            if (vkCreateDescriptorSetLayout(DeviceManager.vkDevice, layoutInfo, null, pDescriptorSetLayout) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create descriptor set layout");
            }

            this.descriptorSetLayout = pDescriptorSetLayout.get(0);
        }
    }

    protected void createPipelineLayout() {
        try (MemoryStack stack = stackPush()) {

            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack);
            pipelineLayoutInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO);
            pipelineLayoutInfo.pSetLayouts(stack.longs(this.descriptorSetLayout));

            if (this.pushConstants != null) {
                VkPushConstantRange.Buffer pushConstantRange = VkPushConstantRange.calloc(1, stack);
                pushConstantRange.size(this.pushConstants.getSize());
                pushConstantRange.offset(0);
                pushConstantRange.stageFlags(VK_SHADER_STAGE_VERTEX_BIT);

                pipelineLayoutInfo.pPushConstantRanges(pushConstantRange);
            }

            LongBuffer pPipelineLayout = stack.longs(VK_NULL_HANDLE);

            if (vkCreatePipelineLayout(DEVICE, pipelineLayoutInfo, null, pPipelineLayout) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline layout");
            }

            pipelineLayout = pPipelineLayout.get(0);
        }
    }

    protected void createDescriptorSets(int frames) {
        DescriptorSets[] replacement = buildDescriptorSets(frames);
        DescriptorSets[] previous = descriptorSets;
        descriptorSets = replacement;
        DescriptorResources.closeFrames(previous, DescriptorSets::cleanUp);
    }

    private DescriptorSets[] buildDescriptorSets(int frames) {
        return DescriptorResources.createFrames(frames, DescriptorSets[]::new,
                frame -> new DescriptorSets(this), DescriptorSets::cleanUp);
    }

    public void scheduleCleanUp() {
        MemoryManager.getInstance().addFrameOp(this::cleanUp);
    }

    public abstract void cleanUp();

    void destroyDescriptorSets() {
        DescriptorSets[] previous = this.descriptorSets;
        this.descriptorSets = null;
        DescriptorResources.closeFrames(previous, DescriptorSets::cleanUp);
    }

    public ManualUBO getManualUBO() {
        return this.manualUBO;
    }

    public void resetDescriptorPool(int i) {
        if (this.descriptorSets != null)
            this.descriptorSets[i].resetIdx();

    }

    public PushConstants getPushConstants() {
        return this.pushConstants;
    }

    public long getLayout() {
        return pipelineLayout;
    }

    public List<ImageDescriptor> getImageDescriptors() {
        return imageDescriptors;
    }

    private StorageBuffer[] storageScratch;

    private StorageBuffer[] storageScratch(int expected) {
        StorageBuffer[] scratch = this.storageScratch;
        if (scratch == null || scratch.length != expected) {
            scratch = new StorageBuffer[expected];
            this.storageScratch = scratch;
        }
        return scratch;
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame) {
        bindWithStorage(commandBuffer, Renderer.getDrawer().getUniformBuffer(), frame, NO_STORAGE_BUFFERS);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame) {
        bindWithStorage(commandBuffer, uniformBuffer, frame, NO_STORAGE_BUFFERS);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame, StorageBuffer storageBuffer) {
        bindDescriptorSets(commandBuffer, Renderer.getDrawer().getUniformBuffer(), frame, storageBuffer);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame,
                                   StorageBuffer storageBuffer) {
        if (storageBuffer == null) {
            bindWithStorage(commandBuffer, uniformBuffer, frame, NO_STORAGE_BUFFERS);
            return;
        }
        if (storageBindings.size() != 1) {
            StorageBinding.validateBuffers(storageBindings, new StorageBuffer[]{storageBuffer});
        }
        StorageBuffer[] scratch = storageScratch(1);
        scratch[0] = storageBuffer;
        try {
            bindWithStorage(commandBuffer, uniformBuffer, frame, scratch);
        } finally {
            scratch[0] = null;
        }
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame,
                                   StorageBuffer first, StorageBuffer second, StorageBuffer third) {
        bindDescriptorSets(commandBuffer, Renderer.getDrawer().getUniformBuffer(), frame, first, second, third);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame,
                                   StorageBuffer first, StorageBuffer second, StorageBuffer third) {
        if (storageBindings.size() != 3) {
            StorageBinding.validateBuffers(storageBindings, new StorageBuffer[]{first, second, third});
        }
        StorageBuffer[] scratch = storageScratch(3);
        scratch[0] = first;
        scratch[1] = second;
        scratch[2] = third;
        try {
            bindWithStorage(commandBuffer, uniformBuffer, frame, scratch);
        } finally {
            scratch[0] = null;
            scratch[1] = null;
            scratch[2] = null;
        }
    }

    /** Supply buffers in builder declaration order; keep them alive until the GPU finishes the draws. */
    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame,
                                   StorageBuffer first, StorageBuffer... remaining) {
        bindDescriptorSets(commandBuffer, Renderer.getDrawer().getUniformBuffer(), frame, first, remaining);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame,
                                   StorageBuffer first, StorageBuffer... remaining) {
        if (remaining == null) throw new IllegalArgumentException("Missing storage buffers");
        int total = remaining.length + 1;
        if (storageBindings.size() != total) {
            StorageBuffer[] storageBuffers = new StorageBuffer[total];
            storageBuffers[0] = first;
            System.arraycopy(remaining, 0, storageBuffers, 1, remaining.length);
            StorageBinding.validateBuffers(storageBindings, storageBuffers);
        }
        StorageBuffer[] scratch = storageScratch(total);
        scratch[0] = first;
        System.arraycopy(remaining, 0, scratch, 1, remaining.length);
        try {
            bindWithStorage(commandBuffer, uniformBuffer, frame, scratch);
        } finally {
            Arrays.fill(scratch, null);
        }
    }

    private void bindWithStorage(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame,
                                 StorageBuffer[] storageBuffers) {
        if (!storageBindings.isEmpty() || storageBuffers.length != 0) {
            StorageBinding.validateBuffers(storageBindings, storageBuffers);
        }
        this.descriptorSets[frame].bindSets(commandBuffer, uniformBuffer, storageBuffers, VK_PIPELINE_BIND_POINT_GRAPHICS);
    }

    static long createShaderModule(ByteBuffer spirvCode) {

        try (MemoryStack stack = stackPush()) {

            VkShaderModuleCreateInfo createInfo = VkShaderModuleCreateInfo.calloc(stack);

            createInfo.sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO);
            createInfo.pCode(spirvCode);

            LongBuffer pShaderModule = stack.mallocLong(1);

            if (vkCreateShaderModule(DEVICE, createInfo, null, pShaderModule) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create shader module");
            }

            return pShaderModule.get(0);
        }
    }

    protected static class DescriptorSets {
        private final Pipeline pipeline;
        private final DescriptorResources resources;
        private final DescriptorSetCache cache;
        private final UBO[] uboArray;
        private final ImageDescriptor[] imageDescriptorArray;
        private final int[] storageBindingNumbers;
        private final int totalDescriptors;
        private final int dynamicOffsetCount;
        private final IntBuffer dynamicOffsets;
        private final long dynamicOffsetsAddress;
        private long setsAddress;

        private final long[] pendingUBs;
        private final long[] pendingImageViews;
        private final long[] pendingImageSamplers;
        private final int[] pendingImageLayouts;
        private final long[] pendingStorageIds;
        private final int[] pendingStorageSizes;

        private long currentSet;
        private int currentIdx = -1;

        DescriptorSets(Pipeline pipeline) {
            this.pipeline = pipeline;
            int ubCount = pipeline.buffers.size();
            int imgCount = pipeline.imageDescriptors.size();
            int storageCount = pipeline.storageBindings.size();
            this.uboArray = pipeline.buffers.toArray(new UBO[0]);
            this.imageDescriptorArray = pipeline.imageDescriptors.toArray(new ImageDescriptor[0]);
            this.storageBindingNumbers = new int[storageCount];
            for (int i = 0; i < storageCount; i++) {
                this.storageBindingNumbers[i] = pipeline.storageBindings.get(i).binding();
            }
            this.totalDescriptors = ubCount + imgCount + storageCount;

            this.pendingUBs = ubCount > 0 ? new long[ubCount] : null;
            this.pendingImageViews = imgCount > 0 ? new long[imgCount] : null;
            this.pendingImageSamplers = imgCount > 0 ? new long[imgCount] : null;
            this.pendingImageLayouts = imgCount > 0 ? new int[imgCount] : null;
            this.pendingStorageIds = storageCount > 0 ? new long[storageCount] : null;
            this.pendingStorageSizes = storageCount > 0 ? new int[storageCount] : null;

            this.resources = DescriptorResources.create(new DescriptorResources.Backend() {
                public IntBuffer allocateOffsets(int count) { return MemoryUtil.memAllocInt(count); }
                public void freeOffsets(IntBuffer offsets) { MemoryUtil.memFree(offsets); }
                public long createPool(int capacity) { return DescriptorSets.this.createDescriptorPool(capacity); }
                public LongBuffer allocateSetStorage(int capacity) { return MemoryUtil.memAllocLong(capacity); }
                public void allocateSets(long pool, int capacity, LongBuffer storage) {
                    DescriptorSets.this.allocateDescriptorSets(pool, capacity, storage);
                }
                public void freeSetStorage(LongBuffer storage) { MemoryUtil.memFree(storage); }
                public void destroyPool(long pool) { vkDestroyDescriptorPool(DEVICE, pool, null); }
                public void retirePool(long pool) {
                    MemoryManager.getInstance().addFrameOp(() -> vkDestroyDescriptorPool(DEVICE, pool, null));
                }
            }, 10, ubCount);
            this.dynamicOffsets = this.resources.offsets();
            this.dynamicOffsetCount = ubCount;
            this.dynamicOffsetsAddress = ubCount > 0 ? MemoryUtil.memAddress(this.dynamicOffsets) : 0L;
            this.setsAddress = MemoryUtil.memAddress(this.resources.sets());
            this.cache = new DescriptorSetCache(this.resources.capacity(), ubCount, imgCount, storageCount);
        }

        protected void bindSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, StorageBuffer[] storageBuffers,
                                int bindPoint) {
            this.updateUniforms(uniformBuffer);
            this.updateDescriptorSet(uniformBuffer, storageBuffers);

            nvkCmdBindDescriptorSets(commandBuffer, bindPoint, pipeline.pipelineLayout,
                    0, 1, this.setsAddress + ((long) this.currentIdx << 3),
                    this.dynamicOffsetCount, this.dynamicOffsetsAddress);
        }

        private void updateUniforms(UniformBuffer globalUB) {
            UniformUploadBatch.update(pipeline.buffers, globalUB, this.dynamicOffsets, UniformBuffer.getAlignment());
        }

        private void resolvePending(UniformBuffer uniformBuffer, StorageBuffer[] storageBuffers) {
            UBO[] ubos = this.uboArray;
            for (int i = 0; i < ubos.length; i++) {
                UniformBuffer ub = ubos[i].getUniformBuffer();
                if (ub == null) {
                    ub = uniformBuffer;
                }
                this.pendingUBs[i] = ub.getId();
            }

            ImageDescriptor[] imgs = this.imageDescriptorArray;
            for (int j = 0; j < imgs.length; j++) {
                ImageDescriptor imageDescriptor = imgs[j];
                VulkanImage image = imageDescriptor.getImage();
                if (imageDescriptor.isReadOnlyLayout
                        && image.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
                    image.readOnlyLayout();
                }
                this.pendingImageViews[j] = imageDescriptor.getImageView(image);
                this.pendingImageSamplers[j] = imageDescriptor.getSampler(image);
                this.pendingImageLayouts[j] = imageDescriptor.getLayout();
            }

            for (int j = 0; j < storageBuffers.length; j++) {
                StorageBuffer storageBuffer = storageBuffers[j];
                this.pendingStorageIds[j] = storageBuffer.getId();
                this.pendingStorageSizes[j] = storageBuffer.getBufferSize();
            }
        }

        private void updateDescriptorSet(UniformBuffer uniformBuffer, StorageBuffer[] storageBuffers) {
            if (this.cache.syncEpoch(Renderer.getDescriptorEpoch())) {
                this.currentIdx = -1;
            }
            resolvePending(uniformBuffer, storageBuffers);

            if (this.cache.matchesCurrent(this.pendingUBs, this.pendingImageViews, this.pendingImageSamplers,
                    this.pendingImageLayouts, this.pendingStorageIds, this.pendingStorageSizes)) {
                return;
            }

            int reusable = this.cache.findReusable(this.pendingUBs, this.pendingImageViews, this.pendingImageSamplers,
                    this.pendingImageLayouts, this.pendingStorageIds, this.pendingStorageSizes);
            if (reusable >= 0) {
                this.currentIdx = reusable;
                this.currentSet = this.resources.sets().get(reusable);
                return;
            }

            if (this.cache.needsGrow()) {
                int newCapacity = Math.multiplyExact(this.resources.capacity(), 2);
                this.resources.grow(newCapacity);
                this.setsAddress = MemoryUtil.memAddress(this.resources.sets());
                this.cache.onPoolGrown(newCapacity);
            }

            int nextIndex = this.cache.peekNextIndex();
            long targetSet = this.resources.sets().get(nextIndex);

            if (this.totalDescriptors > 0) {
                writeDescriptorSet(targetSet);
            }

            this.cache.recordNew(this.pendingUBs, this.pendingImageViews, this.pendingImageSamplers,
                    this.pendingImageLayouts, this.pendingStorageIds, this.pendingStorageSizes);
            this.currentIdx = nextIndex;
            this.currentSet = targetSet;
        }

        private void writeDescriptorSet(long targetSet) {
            UBO[] ubos = this.uboArray;
            ImageDescriptor[] imgs = this.imageDescriptorArray;
            int[] storageBindings = this.storageBindingNumbers;
            int totalBuffers = ubos.length + storageBindings.length;

            try (MemoryStack stack = stackPush()) {
                long writesAddr = stack.ncalloc(VkWriteDescriptorSet.ALIGNOF, this.totalDescriptors, VkWriteDescriptorSet.SIZEOF);
                long bufInfosAddr = totalBuffers > 0
                        ? stack.ncalloc(VkDescriptorBufferInfo.ALIGNOF, totalBuffers, VkDescriptorBufferInfo.SIZEOF) : 0L;
                long imgInfosAddr = imgs.length > 0
                        ? stack.ncalloc(VkDescriptorImageInfo.ALIGNOF, imgs.length, VkDescriptorImageInfo.SIZEOF) : 0L;

                long writePtr = writesAddr;
                long bufInfoPtr = bufInfosAddr;
                for (int i = 0; i < ubos.length; i++) {
                    UBO ubo = ubos[i];
                    VkDescriptorBufferInfo.nbuffer(bufInfoPtr, this.pendingUBs[i]);
                    VkDescriptorBufferInfo.nrange(bufInfoPtr, ubo.getSize());

                    VkWriteDescriptorSet.nsType(writePtr, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                    VkWriteDescriptorSet.ndstSet(writePtr, targetSet);
                    VkWriteDescriptorSet.ndstBinding(writePtr, ubo.getBinding());
                    VkWriteDescriptorSet.ndescriptorCount(writePtr, 1);
                    VkWriteDescriptorSet.ndescriptorType(writePtr, ubo.getType());
                    MemoryUtil.memPutAddress(writePtr + VkWriteDescriptorSet.PBUFFERINFO, bufInfoPtr);

                    writePtr += VkWriteDescriptorSet.SIZEOF;
                    bufInfoPtr += VkDescriptorBufferInfo.SIZEOF;
                }

                long imgInfoPtr = imgInfosAddr;
                for (int j = 0; j < imgs.length; j++) {
                    ImageDescriptor imageDescriptor = imgs[j];
                    VkDescriptorImageInfo.nimageLayout(imgInfoPtr, this.pendingImageLayouts[j]);
                    VkDescriptorImageInfo.nimageView(imgInfoPtr, this.pendingImageViews[j]);
                    if (imageDescriptor.useSampler) {
                        VkDescriptorImageInfo.nsampler(imgInfoPtr, this.pendingImageSamplers[j]);
                    }

                    VkWriteDescriptorSet.nsType(writePtr, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                    VkWriteDescriptorSet.ndstSet(writePtr, targetSet);
                    VkWriteDescriptorSet.ndstBinding(writePtr, imageDescriptor.getBinding());
                    VkWriteDescriptorSet.ndescriptorCount(writePtr, 1);
                    VkWriteDescriptorSet.ndescriptorType(writePtr, imageDescriptor.getType());
                    MemoryUtil.memPutAddress(writePtr + VkWriteDescriptorSet.PIMAGEINFO, imgInfoPtr);

                    writePtr += VkWriteDescriptorSet.SIZEOF;
                    imgInfoPtr += VkDescriptorImageInfo.SIZEOF;
                }

                for (int j = 0; j < storageBindings.length; j++) {
                    VkDescriptorBufferInfo.nbuffer(bufInfoPtr, this.pendingStorageIds[j]);
                    VkDescriptorBufferInfo.nrange(bufInfoPtr, this.pendingStorageSizes[j]);

                    VkWriteDescriptorSet.nsType(writePtr, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                    VkWriteDescriptorSet.ndstSet(writePtr, targetSet);
                    VkWriteDescriptorSet.ndstBinding(writePtr, storageBindings[j]);
                    VkWriteDescriptorSet.ndescriptorCount(writePtr, 1);
                    VkWriteDescriptorSet.ndescriptorType(writePtr, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                    MemoryUtil.memPutAddress(writePtr + VkWriteDescriptorSet.PBUFFERINFO, bufInfoPtr);

                    writePtr += VkWriteDescriptorSet.SIZEOF;
                    bufInfoPtr += VkDescriptorBufferInfo.SIZEOF;
                }

                nvkUpdateDescriptorSets(DEVICE, this.totalDescriptors, writesAddr, 0, 0L);
            }
        }

        private void allocateDescriptorSets(long pool, int capacity, LongBuffer storage) {
            try (MemoryStack stack = stackPush()) {
                LongBuffer layout = stack.mallocLong(capacity);
                for (int i = 0; i < capacity; ++i) layout.put(i, pipeline.descriptorSetLayout);

                VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack);
                allocInfo.sType$Default();
                allocInfo.descriptorPool(pool);
                allocInfo.pSetLayouts(layout);

                int result = vkAllocateDescriptorSets(DEVICE, allocInfo, storage);
                if (result != VK_SUCCESS) {
                    throw new RuntimeException("Failed to allocate descriptor sets. Result:" + result);
                }
            }
        }

        private long createDescriptorPool(int capacity) {
            try (MemoryStack stack = stackPush()) {
                VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(
                        pipeline.buffers.size() + pipeline.imageDescriptors.size() + (pipeline.storageBindings.isEmpty() ? 0 : 1), stack);

                int i;
                for (i = 0; i < pipeline.buffers.size(); ++i) {
                    VkDescriptorPoolSize uniformBufferPoolSize = poolSizes.get(i);
                    uniformBufferPoolSize.type(pipeline.buffers.get(i).getType());
                    uniformBufferPoolSize.descriptorCount(capacity);
                }

                for (; i < pipeline.buffers.size() + pipeline.imageDescriptors.size(); ++i) {
                    VkDescriptorPoolSize textureSamplerPoolSize = poolSizes.get(i);
                    textureSamplerPoolSize.type(pipeline.imageDescriptors.get(i - pipeline.buffers.size()).getType());
                    textureSamplerPoolSize.descriptorCount(capacity);
                }

                if (!pipeline.storageBindings.isEmpty()) {
                    poolSizes.get(i).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .descriptorCount(Math.multiplyExact(capacity, pipeline.storageBindings.size()));
                }

                VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack);
                poolInfo.sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO);
                poolInfo.pPoolSizes(poolSizes);
                poolInfo.maxSets(capacity);

                LongBuffer pool = stack.callocLong(1);
                if (vkCreateDescriptorPool(DEVICE, poolInfo, null, pool) != VK_SUCCESS) {
                    throw new RuntimeException("Failed to create descriptor pool");
                }
                return pool.get(0);
            }
        }

        public void resetIdx() {
            this.currentIdx = -1;
            this.cache.resetFrame();
        }

        private void cleanUp() {
            this.resources.close();
        }

    }

    public static class Builder {

        public static GraphicsPipeline createGraphicsPipeline(VertexFormat format, String path) {
            Pipeline.Builder pipelineBuilder = new Pipeline.Builder(format, path);
            pipelineBuilder.parseBindingsJSON();
            pipelineBuilder.compileShaders();
            return pipelineBuilder.createGraphicsPipeline();
        }

        final VertexFormat vertexFormat;
        final String shaderPath;
        List<UBO> UBOs;
        ManualUBO manualUBO;
        PushConstants pushConstants;
        List<ImageDescriptor> imageDescriptors;
        int nextBinding;
        final List<StorageBinding> storageBindings = new ArrayList<>();

        SPIRV vertShaderSPIRV;
        SPIRV fragShaderSPIRV;
        SPIRV tescShaderSPIRV;
        SPIRV teseShaderSPIRV;
        int patchControlPoints;

        RenderPass renderPass;

        public Builder(VertexFormat vertexFormat, String path) {
            this.vertexFormat = vertexFormat;
            this.shaderPath = path;
        }

        public Builder(VertexFormat vertexFormat) {
            this(vertexFormat, null);
        }

        public GraphicsPipeline createGraphicsPipeline() {
            Validate.isTrue(this.imageDescriptors != null && this.UBOs != null
                            && this.vertShaderSPIRV != null && this.fragShaderSPIRV != null,
                    "Cannot create Pipeline: resources missing");
            Validate.isTrue((this.tescShaderSPIRV == null) == (this.teseShaderSPIRV == null)
                            && (this.tescShaderSPIRV != null) == (this.patchControlPoints > 0),
                    "Cannot create Pipeline: incomplete tessellation state");

            validateStorageBufferBinding();
            if (this.manualUBO != null)
                this.UBOs.add(this.manualUBO);

            return new GraphicsPipeline(this);
        }

        /** Replace storage bindings with one vertex-stage storage buffer in descriptor set 0. */
        public void setStorageBufferBinding(int binding) {
            if (binding < 0) throw new IllegalArgumentException("Storage buffer binding must be nonnegative");
            storageBindings.clear();
            addStorageBufferBinding(binding, VK_SHADER_STAGE_VERTEX_BIT);
        }

        /** Append one storage buffer in descriptor set 0, in per-draw argument order. */
        public void addStorageBufferBinding(int binding, int stageFlags) {
            if (binding < 0) throw new IllegalArgumentException("Storage buffer binding must be nonnegative");
            if (stageFlags == 0 || (stageFlags & ~VK_SHADER_STAGE_ALL_GRAPHICS) != 0 && stageFlags != VK_SHADER_STAGE_ALL)
                throw new IllegalArgumentException("Invalid graphics storage buffer stage flags: " + stageFlags);
            if (storageBindings.stream().anyMatch(storage -> storage.binding() == binding))
                throw new IllegalArgumentException("Duplicate storage buffer binding: " + binding);
            storageBindings.add(new StorageBinding(binding, stageFlags));
        }

        void validateStorageBufferBinding() {
            for (StorageBinding storage : storageBindings) {
                int binding = storage.binding();
                if ((manualUBO != null && manualUBO.getBinding() == binding)
                        || UBOs.stream().anyMatch(ubo -> ubo.getBinding() == binding)
                        || imageDescriptors.stream().anyMatch(image -> image.getBinding() == binding)) {
                    throw new IllegalArgumentException("Storage buffer binding already in use: " + binding);
                }
            }
        }

        public void setUniforms(List<UBO> UBOs, List<ImageDescriptor> imageDescriptors) {
            this.UBOs = UBOs;
            this.imageDescriptors = imageDescriptors;
        }

        public List<UBO> uniformBuffers() { return List.copyOf(this.UBOs); }

        public RawShaderBytecode snapshotGraphicsBytecode() {
            return RawShaderBytecode.capture(this.vertShaderSPIRV, this.fragShaderSPIRV);
        }

        public void setSPIRVs(SPIRV vertShaderSPIRV, SPIRV fragShaderSPIRV) {
            this.vertShaderSPIRV = vertShaderSPIRV;
            this.fragShaderSPIRV = fragShaderSPIRV;
            this.tescShaderSPIRV = null;
            this.teseShaderSPIRV = null;
            this.patchControlPoints = 0;
        }

        public void setTessellationSPIRVs(SPIRV control, SPIRV evaluation, int patchControlPoints) {
            if (control == null || evaluation == null || patchControlPoints <= 0) {
                throw new IllegalArgumentException("Tessellation requires both stages and a positive patch size");
            }
            this.tescShaderSPIRV = control;
            this.teseShaderSPIRV = evaluation;
            this.patchControlPoints = patchControlPoints;
        }

        public void compileShaders() {
            String resourcePath = "/assets/vulkanmod/shaders/";

            setSPIRVs(compileShaderAbsoluteFile(String.format("%s%s.vsh", resourcePath, this.shaderPath), ShaderKind.VERTEX_SHADER),
                    compileShaderAbsoluteFile(String.format("%s%s.fsh", resourcePath, this.shaderPath), ShaderKind.FRAGMENT_SHADER));
        }

        public void compileShaders(String name, String vsh, String fsh) {
            setSPIRVs(compileShader(String.format("%s.vsh", name), vsh, ShaderKind.VERTEX_SHADER),
                    compileShader(String.format("%s.fsh", name), fsh, ShaderKind.FRAGMENT_SHADER));
        }

        public void parseBindingsJSON() {
            Validate.notNull(this.shaderPath, "Cannot parse bindings: shaderPath is null");

            this.UBOs = new ArrayList<>();
            this.imageDescriptors = new ArrayList<>();

            JsonObject jsonObject;

            String resourcePath = String.format("/assets/vulkanmod/shaders/%s.json", this.shaderPath);
            InputStream stream = openResource(resourcePath);

            if (stream == null)
                throw new NullPointerException(String.format("Failed to load: %s", resourcePath));

            jsonObject = GsonHelper.parse(new InputStreamReader(stream, StandardCharsets.UTF_8));

            JsonArray jsonUbos = GsonHelper.getAsJsonArray(jsonObject, "UBOs", null);
            JsonArray jsonManualUbos = GsonHelper.getAsJsonArray(jsonObject, "ManualUBOs", null);
            JsonArray jsonSamplers = GsonHelper.getAsJsonArray(jsonObject, "samplers", null);
            JsonArray jsonPushConstants = GsonHelper.getAsJsonArray(jsonObject, "PushConstants", null);

            if (jsonUbos != null) {
                for (JsonElement jsonelement : jsonUbos) {
                    this.parseUboNode(jsonelement);
                }
            }

            if (jsonManualUbos != null) {
                this.parseManualUboNode(jsonManualUbos.get(0));
            }

            if (jsonSamplers != null) {
                for (JsonElement jsonelement : jsonSamplers) {
                    this.parseSamplerNode(jsonelement);
                }
            }

            if (jsonPushConstants != null) {
                this.parsePushConstantNode(jsonPushConstants);
            }
        }

        private static InputStream openResource(String resourcePath) {
            String classLoaderPath = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
            ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
            if (contextClassLoader != null) {
                InputStream stream = contextClassLoader.getResourceAsStream(classLoaderPath);
                if (stream != null) {
                    return stream;
                }
            }
            return Pipeline.class.getResourceAsStream(resourcePath);
        }

        private void parseUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "UBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int type = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            JsonArray fields = GsonHelper.getAsJsonArray(jsonobject, "fields");

            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement2 : fields) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement2, "uniform");

                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int j = GsonHelper.getAsInt(jsonobject2, "count");

                builder.addUniformInfo(type2, name, j);

            }
            UBO ubo = builder.buildUBO(binding, type);

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.UBOs.add(ubo);
        }

        private void parseManualUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "ManualUBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int stage = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            int size = GsonHelper.getAsInt(jsonobject, "size");

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.manualUBO = new ManualUBO(binding, stage, size);
        }

        private void parseSamplerNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "Sampler");
            String name = GsonHelper.getAsString(jsonobject, "name");

            int imageIdx = VTextureSelector.getTextureIdx(name);
            this.imageDescriptors.add(new ImageDescriptor(this.nextBinding, "sampler2D", name, imageIdx));
            this.nextBinding++;
        }

        private void parsePushConstantNode(JsonArray jsonArray) {
            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement : jsonArray) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement, "PC");

                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int j = GsonHelper.getAsInt(jsonobject2, "count");

                builder.addUniformInfo(type2, name, j);
            }

            this.pushConstants = builder.buildPushConstant();
        }

        public static int getStageFromString(String s) {
            return switch (s) {
                case "vertex" -> VK_SHADER_STAGE_VERTEX_BIT;
                case "tessellation_control" -> VK_SHADER_STAGE_TESSELLATION_CONTROL_BIT;
                case "tessellation_evaluation" -> VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT;
                case "fragment" -> VK_SHADER_STAGE_FRAGMENT_BIT;
                case "all" -> VK_SHADER_STAGE_ALL_GRAPHICS;
                case "compute" -> VK_SHADER_STAGE_COMPUTE_BIT;

                default -> throw new RuntimeException("cannot identify type..");
            };
        }
    }
}
