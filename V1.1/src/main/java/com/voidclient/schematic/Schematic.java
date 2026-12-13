package com.voidclient.schematic;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A building plan: a box of blocks (air = nothing to place). Loads the three common formats:
 * Litematica ({@code .litematic}), Sponge/WorldEdit ({@code .schem}) and vanilla structure
 * blocks ({@code .nbt}). Only the block type is kept; orientation (stairs, logs...) is not.
 */
public final class Schematic {
    public final String name;
    public final int sizeX, sizeY, sizeZ;
    private final Block[] blocks;

    private Schematic(String name, int sizeX, int sizeY, int sizeZ) {
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || (long) sizeX * sizeY * sizeZ > 4_000_000L) {
            throw new IllegalArgumentException("Schematic is empty or too large (" + sizeX + "×" + sizeY + "×" + sizeZ + ", max 4 million blocks)");
        }
        this.name = name;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.blocks = new Block[sizeX * sizeY * sizeZ];
    }

    /** Block to build at a position, or null for none. */
    public Block get(int x, int y, int z) {
        if (x < 0 || y < 0 || z < 0 || x >= sizeX || y >= sizeY || z >= sizeZ) return null;
        return blocks[(y * sizeZ + z) * sizeX + x];
    }

    private void set(int x, int y, int z, Block block) {
        if (x < 0 || y < 0 || z < 0 || x >= sizeX || y >= sizeY || z >= sizeZ) return;
        blocks[(y * sizeZ + z) * sizeX + x] = buildable(block) ? block : null;
    }

    private static boolean buildable(Block b) {
        return b != null && b != Blocks.AIR && b != Blocks.CAVE_AIR && b != Blocks.VOID_AIR && b != Blocks.STRUCTURE_VOID
                && b.asItem() != net.minecraft.item.Items.AIR;
    }

    public int total() {
        int n = 0;
        for (Block b : blocks) if (b != null) n++;
        return n;
    }

    /** Block -> how many the plan needs. */
    public Map<Block, Integer> materials() {
        Map<Block, Integer> out = new LinkedHashMap<>();
        for (Block b : blocks) if (b != null) out.merge(b, 1, Integer::sum);
        return out;
    }

    private static Block block(String id) {
        Identifier ident = Identifier.tryParse(id.contains("[") ? id.substring(0, id.indexOf('[')) : id);
        return ident == null ? null : Registries.BLOCK.getOptionalValue(ident).orElse(null);
    }

    // ------------------------------------------------------------------ loading

    public static Schematic load(Path file) throws IOException {
        String name = file.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        NbtCompound root = NbtIo.readCompressed(file, NbtSizeTracker.of(256L * 1024 * 1024));
        if (lower.endsWith(".litematic")) return litematic(name, root);
        if (lower.endsWith(".schem")) return sponge(name, root);
        if (lower.endsWith(".nbt")) return structure(name, root);
        throw new IOException("Unknown schematic format: " + name + " (use .litematic, .schem or .nbt)");
    }

    /** Litematica: one or more regions, each with a palette and bit-packed block states. */
    private static Schematic litematic(String name, NbtCompound root) throws IOException {
        NbtCompound regions = root.getCompoundOrEmpty("Regions");
        if (regions.getKeys().isEmpty()) throw new IOException("No regions in " + name);
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        List<int[]> boxes = new ArrayList<>();
        List<NbtCompound> list = new ArrayList<>();
        for (String key : regions.getKeys()) {
            NbtCompound r = regions.getCompoundOrEmpty(key);
            NbtCompound pos = r.getCompoundOrEmpty("Position"), size = r.getCompoundOrEmpty("Size");
            int px = pos.getInt("x", 0), py = pos.getInt("y", 0), pz = pos.getInt("z", 0);
            int sx = size.getInt("x", 0), sy = size.getInt("y", 0), sz = size.getInt("z", 0);
            if (sx == 0 || sy == 0 || sz == 0) continue;
            // negative sizes extend towards negative coordinates
            int x0 = sx < 0 ? px + sx + 1 : px, y0 = sy < 0 ? py + sy + 1 : py, z0 = sz < 0 ? pz + sz + 1 : pz;
            int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
            boxes.add(new int[]{x0, y0, z0, ax, ay, az});
            list.add(r);
            minX = Math.min(minX, x0);
            minY = Math.min(minY, y0);
            minZ = Math.min(minZ, z0);
            maxX = Math.max(maxX, x0 + ax - 1);
            maxY = Math.max(maxY, y0 + ay - 1);
            maxZ = Math.max(maxZ, z0 + az - 1);
        }
        if (list.isEmpty()) throw new IOException("No blocks in " + name);
        Schematic out = new Schematic(name, maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1);
        for (int i = 0; i < list.size(); i++) {
            NbtCompound r = list.get(i);
            int[] b = boxes.get(i);
            NbtList paletteTag = r.getListOrEmpty("BlockStatePalette");
            Block[] palette = new Block[paletteTag.size()];
            for (int p = 0; p < palette.length; p++) palette[p] = block(paletteTag.getCompoundOrEmpty(p).getString("Name", "minecraft:air"));
            long[] data = r.getLongArray("BlockStates").orElse(new long[0]);
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.length - 1)));
            long mask = (1L << bits) - 1;
            long volume = (long) b[3] * b[4] * b[5];
            for (long index = 0; index < volume; index++) {
                long bitStart = index * bits;
                int word = (int) (bitStart >>> 6), offset = (int) (bitStart & 63);
                if (word >= data.length) break;
                long value = data[word] >>> offset;
                if (offset + bits > 64 && word + 1 < data.length) value |= data[word + 1] << (64 - offset); // spans two longs
                int id = (int) (value & mask);
                if (id <= 0 || id >= palette.length) continue;
                int x = (int) (index % b[3]), z = (int) (index / b[3] % b[5]), y = (int) (index / ((long) b[3] * b[5]));
                out.set(b[0] - minX + x, b[1] - minY + y, b[2] - minZ + z, palette[id]);
            }
        }
        return out;
    }

    /** Sponge schematic v2 (fields at the root) and v3 (under "Schematic" &gt; "Blocks"). */
    private static Schematic sponge(String name, NbtCompound root) throws IOException {
        NbtCompound s = root.contains("Schematic") ? root.getCompoundOrEmpty("Schematic") : root;
        int w = s.getInt("Width", 0) & 0xFFFF, h = s.getInt("Height", 0) & 0xFFFF, l = s.getInt("Length", 0) & 0xFFFF;
        NbtCompound holder = s.contains("Blocks") ? s.getCompoundOrEmpty("Blocks") : s;
        NbtCompound paletteTag = holder.getCompoundOrEmpty("Palette");
        byte[] data = holder.getByteArray(holder.contains("Data") ? "Data" : "BlockData").orElse(new byte[0]);
        if (paletteTag.getKeys().isEmpty() || data.length == 0) throw new IOException("No block data in " + name);
        Map<Integer, Block> palette = new LinkedHashMap<>();
        for (String key : paletteTag.getKeys()) palette.put(paletteTag.getInt(key, 0), block(key));
        Schematic out = new Schematic(name, w, h, l);
        int index = 0, i = 0;
        while (i < data.length && index < w * h * l) {
            int value = 0, shift = 0;
            while (true) { // varint
                byte bt = data[i++];
                value |= (bt & 0x7F) << shift;
                if ((bt & 0x80) == 0 || i >= data.length) break;
                shift += 7;
            }
            int x = index % w, z = index / w % l, y = index / (w * l);
            out.set(x, y, z, palette.get(value));
            index++;
        }
        return out;
    }

    /** Vanilla structure block file. */
    private static Schematic structure(String name, NbtCompound root) throws IOException {
        NbtList size = root.getListOrEmpty("size");
        if (size.size() < 3) throw new IOException("Not a structure file: " + name);
        Schematic out = new Schematic(name, size.getInt(0, 0), size.getInt(1, 0), size.getInt(2, 0));
        NbtList paletteTag = root.getListOrEmpty("palette");
        if (paletteTag.isEmpty()) paletteTag = root.getListOrEmpty("palettes").getListOrEmpty(0);
        Block[] palette = new Block[paletteTag.size()];
        for (int p = 0; p < palette.length; p++) palette[p] = block(paletteTag.getCompoundOrEmpty(p).getString("Name", "minecraft:air"));
        NbtList blocks = root.getListOrEmpty("blocks");
        for (int i = 0; i < blocks.size(); i++) {
            NbtCompound b = blocks.getCompoundOrEmpty(i);
            NbtList pos = b.getListOrEmpty("pos");
            int state = b.getInt("state", -1);
            if (pos.size() < 3 || state < 0 || state >= palette.length) continue;
            out.set(pos.getInt(0, 0), pos.getInt(1, 0), pos.getInt(2, 0), palette[state]);
        }
        return out;
    }
}
