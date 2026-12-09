package net.vulkanmod.vulkan.shader.layout;

import net.vulkanmod.vulkan.shader.Uniforms;
import net.vulkanmod.vulkan.util.MappedBuffer;
import net.vulkanmod.vulkan.util.VUtil;

import java.util.function.IntSupplier;
import java.util.function.Supplier;

public class Vec1i extends Uniform {
    private static final Supplier<Integer> ZERO_SUPPLIER = () -> 0;
    private static final IntSupplier ZERO_PRIMITIVE_SUPPLIER = () -> 0;

    private Supplier<Integer> intSupplier;
    private IntSupplier primitiveIntSupplier;

    public Vec1i(Info info) {
        super(info);
    }

    void setSupplier() {
        this.intSupplier = Uniforms.vec1i_uniformMap.get(this.info.name);
        if (this.intSupplier == null) {
            this.intSupplier = ZERO_SUPPLIER;
            this.primitiveIntSupplier = ZERO_PRIMITIVE_SUPPLIER;
        } else {
            this.primitiveIntSupplier = Uniforms.getPrimitiveIntSupplier(this.info.name, this.intSupplier);
        }
    }

    @Override
    public void setSupplier(Supplier<MappedBuffer> supplier) {
        clearDefault();
        this.intSupplier = () -> supplier.get().getInt(0);
        this.primitiveIntSupplier = () -> supplier.get().getInt(0);
    }

    @Override
    public boolean hasSupplier() {
        return this.intSupplier != null;
    }

    @Override
    public boolean hasExplicitSupplier() {
        return this.intSupplier != null && this.intSupplier != ZERO_SUPPLIER;
    }

    void update(long ptr) {
        if (writeDefault(ptr)) return;
        int i = this.primitiveIntSupplier != null
                ? this.primitiveIntSupplier.getAsInt()
                : this.intSupplier.get();
        VUtil.UNSAFE.putInt(ptr + this.offset, i);
    }
}
