package net.vulkanmod.vulkan.shader.layout;

import net.vulkanmod.vulkan.shader.descriptor.UBO;

import java.util.ArrayList;
import java.util.List;

public abstract class AlignedStruct {

    protected List<Uniform> uniforms = new ArrayList<>();
    private final Uniform[] uniformArray;
    protected int size;

    protected AlignedStruct(List<Uniform.Info> infoList, int size) {
        this.size = size;

        if (infoList == null || infoList.isEmpty()) {
            this.uniformArray = new Uniform[0];
            return;
        }

        Uniform[] arr = new Uniform[infoList.size()];
        for (int i = 0; i < arr.length; i++) {
            Uniform uniform = Uniform.createField(infoList.get(i));
            this.uniforms.add(uniform);
            arr[i] = uniform;
        }
        this.uniformArray = arr;
    }

    public void update(long ptr) {
        Uniform[] arr = this.uniformArray;
        for (int i = 0, len = arr.length; i < len; i++) {
            arr[i].update(ptr);
        }
    }

    public List<Uniform> getUniforms() {
        return this.uniforms;
    }

    public int getSize() {
        return size;
    }

    public static class Builder {

        final List<Uniform.Info> uniformsInfo = new ArrayList<>();
        protected int currentOffset = 0;

        public void addUniformInfo(String type, String name, int count) {
            append(Uniform.createUniformInfo(type, name, count));
        }

        public void addUniformInfo(String type, String name) {
            append(Uniform.createUniformInfo(type, name));
        }

        public void addUniformArrayInfo(String type, String name, int length) {
            append(Uniform.createUniformArrayInfo(type, name, length));
        }

        private void append(Uniform.Info info) {
            long aligned = (long) this.currentOffset + ((info.align - (this.currentOffset % info.align)) % info.align);
            if (aligned + info.size > Integer.MAX_VALUE / 4) {
                throw new IllegalArgumentException("Uniform block extent exceeds byte capacity");
            }
            info.offset = (int) aligned;
            this.currentOffset = info.offset + info.size;
            this.uniformsInfo.add(info);
        }

        public UBO buildUBO(int binding, int stages) {

            return new UBO(binding, stages, this.currentOffset * 4, this.uniformsInfo);
        }

        public PushConstants buildPushConstant() {
            if(this.uniformsInfo.isEmpty()) return null;
            return new PushConstants(this.uniformsInfo, this.currentOffset * 4);
        }

    }

}
