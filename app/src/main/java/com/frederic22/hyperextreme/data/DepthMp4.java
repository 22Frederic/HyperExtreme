package com.frederic22.hyperextreme.data;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 小米视频景深的非分片 MP4。只读索引，主视频包直接从输入文件转移到 mdat。 */
final class DepthMp4 {
    static final class Box {
        final FileChannel file;
        final long start, end;
        Box(FileChannel file, long start, long end) {
            this.file = file;
            this.start = start;
            this.end = end;
        }

        ByteBuffer read(long pos, int n) throws IOException {
            check(n >= 0 && pos >= 0 && pos <= end - start - n);
            ByteBuffer buf = ByteBuffer.allocate(n);
            while (buf.hasRemaining()) {
                if (file.read(buf, start + pos + buf.position()) <= 0) throw new EOFException();
            }
            buf.flip();
            return buf;
        }

        Box find(String name, int index) throws IOException {
            for (long p = start; p < end;) {
                ByteBuffer h = read(p - start, 8);
                long size = h.getInt() & 0xffffffffL;
                int type = h.getInt(), header = 8;
                if (size == 1) {
                    size = read(p - start + 8, 8).getLong();
                    header = 16;
                } else if (size == 0) size = end - p;
                check(size >= header && size <= end - p);
                if (type == tag(name) && index-- == 0) return new Box(file, p + header, p + size);
                p += size;
            }
            return null;
        }

        Box child(String name) throws IOException {
            Box b = find(name, 0);
            check(b != null);
            return b;
        }

        ByteBuffer bytes() throws IOException {
            check(end - start <= 32L * 1024 * 1024);
            return read(0, (int)(end - start));
        }
    }

    static void check(boolean ok) throws IOException {
        if (!ok) throw new IOException("Invalid or unsupported MP4 table");
    }

    static int tag(String s) {
        return ByteBuffer.wrap(s.getBytes(StandardCharsets.US_ASCII)).getInt();
    }

    final int width, height, scale, delta, count;
    final boolean hevc;
    final long duration;
    final int editStart;
    final byte[] composition;
    private final int[] displayOrder;
    final int[] sizes;
    final long[] offsets;
    final byte[] description, sync, matrix;
    final FileChannel file;

    DepthMp4(FileChannel file) throws IOException {
        this.file = file;
        Box root = new Box(file, 0, file.size());
        Box movie = root.child("moov");
        check(movie.find("mvex", 0) == null);
        Box track = null;
        for (int i = 0; ; ++i) {
            Box next = movie.find("trak", i);
            if (next == null) break;
            if (next.child("mdia").child("hdlr").read(8, 4).getInt() == tag("vide")) {
                check(track == null);
                track = next;
            }
        }
        check(track != null);
        Box media = track.child("mdia");
        ByteBuffer md = media.child("mdhd").bytes();
        scale = md.getInt(md.get(0) == 1 ? 20 : 12);
        check(scale > 0);
        ByteBuffer tk = track.child("tkhd").bytes();
        matrix = new byte[36];
        tk.position(tk.get(0) == 1 ? 52 : 40);
        tk.get(matrix);
        Box table = media.child("minf").child("stbl");
        ByteBuffer desc = table.child("stsd").bytes();
        int codec = desc.getInt(12);
        hevc = codec == tag("hvc1") || codec == tag("hev1");
        check(desc.getInt(4) == 1 && (hevc || codec == tag("avc1")));
        width = desc.getShort(40) & 65535;
        height = desc.getShort(42) & 65535;
        check(width > 0 && height > 0 && (long)width * height <= Integer.MAX_VALUE / 3);
        description = desc.array();

        ByteBuffer sz = table.child("stsz").bytes();
        int fixed = sz.getInt(4);
        count = sz.getInt(8);
        check(count > 0 && count <= file.size() && count <= Runtime.getRuntime().maxMemory() / 128);
        ByteBuffer times = table.child("stts").bytes();
        int runs = times.getInt(4);
        delta = times.getInt(12);
        check(delta > 0 && runs > 0);
        long total = 0;
        for (int i = 0; i < runs; i++) {
            check(times.getInt(12 + i * 8) == delta && times.getInt(8 + i * 8) > 0);
            total += times.getInt(8 + i * 8);
        }
        check(total == count);
        duration = (long)count * delta;
        check(duration <= 0xffffffffL);
        Box edits = track.find("edts", 0);
        long origin = 0;
        if (edits != null) {
            ByteBuffer edit = edits.child("elst").bytes();
            boolean wide = edit.get(0) == 1;
            check(edit.getInt(4) == 1 && edit.getInt(wide ? 24 : 16) == 65536);
            origin = wide ? edit.getLong(16) : edit.getInt(12);
            check(origin >= 0);
            ByteBuffer mv = movie.child("mvhd").bytes();
            int movieScale = mv.getInt(mv.get(0) == 1 ? 20 : 12);
            long length = wide ? edit.getLong(8) : edit.getInt(8) & 0xffffffffL;
            check(movieScale > 0 && length >= 0 &&
                Math.abs(Math.multiplyExact(length, scale) - duration * movieScale) < scale);
        }
        // DTS 按样本序号递增，PTS 扣除编辑列表偏移后必须恰好覆盖整条恒帧率时间轴。
        check(origin <= Integer.MAX_VALUE);
        editStart = (int)origin;
        Box ctts = table.find("ctts", 0);
        if (ctts == null) {
            check(origin == 0);
            composition = null;
            displayOrder = null;
        } else {
            ByteBuffer pts = ctts.bytes();
            int version = pts.getInt(), entries = pts.getInt();
            check((version == 0 || version == 0x01000000) && entries > 0 &&
                entries <= count && pts.remaining() == 8L * entries);
            composition = pts.array();
            displayOrder = new int[count];
            java.util.BitSet seen = new java.util.BitSet(count);
            int sample = 0;
            for (int i = 0; i < entries; ++i) {
                int n = pts.getInt(), raw = pts.getInt();
                long offset = (version == 0 ? raw & 0xffffffffL : raw) - origin;
                check(n > 0 && n <= count - sample && offset % delta == 0);
                for (int end = sample + n; sample < end; ++sample) {
                    long index = sample + offset / delta;
                    check(index >= 0 && index < count && !seen.get((int)index));
                    seen.set((int)index);
                    displayOrder[sample] = (int)index;
                }
            }
            check(sample == count);
        }
        Box keys = table.find("stss", 0);
        sync = keys == null ? null : keys.bytes().array();
        sizes = new int[count];
        offsets = new long[count];
        ByteBuffer chunks = table.child("stsc").bytes();
        int entries = chunks.getInt(4);
        Box co = table.find("stco", 0);
        ByteBuffer positions = (co == null ? table.child("co64") : co).bytes();
        int n = positions.getInt(4), frame = 0, entry = 0;
        check(entries > 0 && chunks.getInt(8) == 1 && n > 0 && n <= count);
        for (int j = 0; j < n; j++) {
            if (entry + 1 < entries && chunks.getInt(20 + 12 * entry) == j + 1) ++entry;
            int samples = chunks.getInt(12 + 12 * entry);
            check(samples > 0 && samples <= count - frame && chunks.getInt(16 + 12 * entry) == 1);
            long pos = co == null ? positions.getLong(8 + j * 8) : positions.getInt(8 + j * 4) & 0xffffffffL;
            for (int k = 0; k < samples; k++, frame++) {
                int bytes = fixed == 0 ? sz.getInt(12 + frame * 4) : fixed;
                check(bytes > 0 && pos >= 0 && pos <= root.end - bytes);
                offsets[frame] = pos;
                sizes[frame] = bytes;
                pos += bytes;
            }
        }
        check(frame == count && entry + 1 == entries);
    }

    long samplePtsUs(int sample) {
        return ptsUs(displayOrder == null ? sample : displayOrder[sample]);
    }

    long ptsUs(int frame) {
        long ticks = (long)frame * delta;
        return ticks * 1000000L / scale;
    }

    private static byte[] ints(int... values) {
        ByteBuffer buf = ByteBuffer.allocate(values.length * 4);
        for (int x : values) buf.putInt(x);
        return buf.array();
    }

    private static byte[] box(String type, byte[]... parts) {
        int size = 8;
        for (byte[] part : parts) size = Math.addExact(size, part.length);
        ByteBuffer buf = ByteBuffer.allocate(size).putInt(size).putInt(tag(type));
        for (byte[] part : parts) buf.put(part);
        return buf.array();
    }

    private static final byte[] IDENTITY = ints(65536,0,0, 0,65536,0, 0,0,1<<30);

    final class Writer {
        private final RandomAccessFile out;
        private final int[] alphaSizes = new int[count];
        private final long[] alphaOffsets = new long[count];
        private final ByteBuffer copy = ByteBuffer.allocateDirect(256 * 1024);
        private int written;

        Writer(RandomAccessFile out) throws IOException {
            this.out = out;
            out.setLength(0);
            out.write(box("ftyp", ints(tag("isom"), 512, tag("isom"), tag("iso2"), hevc ? tag("iso6") : tag("avc1"), tag("mp41"))));
            // 预留 free + mdat，超过 4 GiB 则改为扩展 mdat。
            out.write(new byte[16]);
        }

        void append(ByteBuffer alpha) throws IOException {
            int i = written;
            check(i < count && alpha.hasRemaining());
            alphaOffsets[i] = out.getFilePointer();
            alphaSizes[i] = alpha.remaining();
            FileChannel channel = out.getChannel();
            while (alpha.hasRemaining()) check(channel.write(alpha) > 0);
            int left = sizes[i];
            while (left > 0) {
                copy.clear();
                copy.limit(Math.min(copy.capacity(), left));
                int n = file.read(copy, offsets[i] + sizes[i] - left);
                check(n > 0);
                copy.flip();
                while (copy.hasRemaining()) check(channel.write(copy) > 0);
                left -= n;
            }
            written++;
        }

        private byte[] track(boolean alpha, boolean wide) {
            int id = alpha ? 2 : 1;
            byte[] header = box("tkhd", ints(alpha ? 2 : 3,0,0,id,0,(int)duration,0,0,0,alpha ? 2 : 0),
                alpha ? IDENTITY : matrix, ints(alpha ? 0 : width << 16, alpha ? 0 : height << 16));
            byte[] edit = box("edts", box("elst", ints(0,1,(int)duration,alpha ? 0 : editStart,65536)));
            byte[] md = box("mdhd", ints(0,0,0,scale,(int)duration,0x55c40000));
            byte[] handler = box("hdlr", ints(0,0,tag(alpha ? "meta" : "vide"),0,0,0),
                (alpha ? "GoPro MET\0" : "VideoHandler\0").getBytes(StandardCharsets.US_ASCII));
            byte[] info = alpha
                ? box("gmhd", box("gmin", ints(0,0x408000,0x80008000,0)),box("text", IDENTITY),box("gpmd", ints(0)))
                : box("vmhd", ints(1,0,0));
            byte[] dinf = box("dinf", box("dref", ints(0,1),box("url ",ints(1))));
            byte[] stsd = alpha ? box("stsd", ints(0,1),box("gpmd",ints(0,1,0))) : box("stsd",description);
            ByteBuffer positions = ByteBuffer.allocate(count * (wide ? 8 : 4));
            for (int i = 0; i < count; ++i) {
                long offset = alphaOffsets[i] + (alpha ? 0 : alphaSizes[i]);
                if (wide) positions.putLong(offset); else positions.putInt((int)offset);
            }
            byte[] table = box("stbl", stsd, box("stts", ints(0,1,count,delta)),
                alpha || composition == null ? new byte[0] : box("ctts", composition),
                alpha || sync == null ? new byte[0] : box("stss",sync),
                box("stsc", ints(0,1,1,1,1)), box("stsz", ints(0,0,count), ints(alpha ? alphaSizes : sizes)),
                box(wide ? "co64" : "stco", ints(0,count), positions.array()));
            return box("trak", header, edit, box("mdia", md, handler, box("minf",info,dinf,table)));
        }

        void finish() throws IOException {
            check(written == count);
            long end = out.getFilePointer();
            boolean wide = end > 0xffffffffL;
            out.seek(32);
            if (wide) {
                out.write(ints(1,tag("mdat")));
                out.writeLong(end - 32);
            } else out.write(ints(8,tag("free"),(int)(end-40),tag("mdat")));
            out.seek(end);
            byte[] mv = box("mvhd", ints(0,0,0,scale,(int)duration,65536,0x01000000,0,0),
                IDENTITY, new byte[24], ints(3));
            out.write(box("moov", mv, track(false,wide), track(true,wide)));
            out.getFD().sync();
            DepthMp4 result = new DepthMp4(out.getChannel());
            check(result.count == count && result.scale == scale && result.delta == delta &&
                result.editStart == editStart && Arrays.equals(result.composition, composition) &&
                Arrays.equals(result.sizes,sizes) && Arrays.equals(result.description,description));
            Box meta = new Box(out.getChannel(),0,out.length()).child("moov").find("trak",1).child("mdia");
            check(meta.child("hdlr").read(8,4).getInt() == tag("meta"));
            Box st = meta.child("minf").child("stbl");
            check(st.child("stsd").read(12,4).getInt() == tag("gpmd"));
            check(Arrays.equals(st.child("stts").bytes().array(),ints(0,1,count,delta)));
            ByteBuffer sz = st.child("stsz").bytes(), pos = st.child(wide ? "co64" : "stco").bytes();
            check(sz.getInt(8) == count && pos.getInt(4) == count);
            for (int i = 0; i < count; ++i) {
                check(sz.getInt(12 + 4*i) == alphaSizes[i]);
                check((wide ? pos.getLong(8 + 8*i) : pos.getInt(8 + 4*i) & 0xffffffffL) == alphaOffsets[i]);
                check(result.offsets[i] == alphaOffsets[i] + alphaSizes[i]);
            }
        }
    }
}
