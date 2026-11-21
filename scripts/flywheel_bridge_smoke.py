"""Run with JAVA_HOME pointing to a JDK; checks the optional Flywheel bridge."""
import os
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
java_bin = Path(os.environ['JAVA_HOME']) / 'bin'
bridge = root / 'src/main/java/net/vulkanmod/compat/sable/flywheel/FlywheelBlockEntityBridge.java'
with tempfile.TemporaryDirectory() as tmp:
    tmp = Path(tmp)
    sources = {
        'net/minecraft/world/level/block/entity/BlockEntity.java': 'package net.minecraft.world.level.block.entity; public class BlockEntity {}',
        'net/neoforged/fml/ModList.java': 'package net.neoforged.fml; public class ModList { public static ModList get(){return new ModList();} public boolean isLoaded(String id){return Boolean.getBoolean("flywheel.loaded");} }',
        'dev/engine_room/flywheel/lib/visualization/VisualizationHelper.java': 'package dev.engine_room.flywheel.lib.visualization; import net.minecraft.world.level.block.entity.BlockEntity; public class VisualizationHelper { public static boolean tryAddBlockEntity(BlockEntity b){return Boolean.getBoolean("flywheel.skip");} }',
        'Smoke.java': 'import net.vulkanmod.compat.sable.flywheel.FlywheelBlockEntityBridge; import net.minecraft.world.level.block.entity.BlockEntity; public class Smoke { public static void main(String[] a){if(FlywheelBlockEntityBridge.tryAdd(new BlockEntity()) != Boolean.parseBoolean(a[0])) throw new AssertionError();} }',
    }
    files = []
    for name, text in sources.items():
        path = tmp / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        files.append(str(path))
    subprocess.run([str(java_bin / 'javac'), '-d', str(tmp), str(bridge), *files], check=True)
    java = str(java_bin / 'java')
    for skip in ('false', 'true'):
        subprocess.run([java, '-cp', str(tmp), '-Dflywheel.loaded=true', '-Dflywheel.skip=' + skip, 'Smoke', skip], check=True)
    (tmp / 'dev/engine_room/flywheel/lib/visualization/VisualizationHelper.class').unlink()
    subprocess.run([java, '-cp', str(tmp), 'Smoke', 'false'], check=True)
print('Flywheel bridge: loaded true/false and absent dependency passed')
