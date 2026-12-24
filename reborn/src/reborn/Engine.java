package reborn;

import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Applies patches to the dex files inside a jar and writes a new jar; every other entry is copied untouched. */
public final class Engine {
    private static final Pattern DEX = Pattern.compile("classes\\d*\\.dex");

    public static final class Result {
        public final Map<String, Integer> hits = new LinkedHashMap<>();
        public final List<String> log = new ArrayList<>();
        public final List<String> errors = new ArrayList<>();
        public final List<String> modifiedDex = new ArrayList<>();
        public boolean ok() { return errors.isEmpty(); }
    }

    private Engine() {}

    public static Result patch(File inJar, File outJar, int api, List<Patch> patches) throws IOException {
        Result res = new Result();
        Opcodes opcodes = Opcodes.forApi(Math.min(api, 36));
        Map<String, byte[]> newDex = new LinkedHashMap<>();

        Set<String> candidates = new HashSet<>();
        List<Patch> active = new ArrayList<>();
        for (Patch p : patches) {
            if (!p.appliesTo(api)) {
                res.log.add("skip " + p.id + " (not for API " + api + ")");
                continue;
            }
            active.add(p);
            for (Patch.Step s : p.steps) candidates.addAll(s.classes);
        }
        if (active.isEmpty()) {
            res.errors.add("none of the selected patches apply to Android API " + api + " (" + String.join("; ", res.log) + ")");
            return res;
        }

        try (ZipFile zip = new ZipFile(inJar)) {
            List<String> dexNames = new ArrayList<>();
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName();
                if (DEX.matcher(n).matches()) dexNames.add(n);
            }
            if (dexNames.isEmpty()) {
                res.errors.add("no classes*.dex in " + inJar.getName() + " (stripped jar? needs the odex/vdex path)");
                return res;
            }

            for (String name : dexNames) {
                // Read the entry bytes and build the dex directly. DexFileFactory.loadDexEntry()'s zip container does not
                // recognise dex version 041 (the Android 15+ dex-container format Samsung One UI ships), so it would report
                // the entry as missing; DexBackedDexFile reads 035 through 041 from the raw bytes.
                byte[] dexBytes;
                try (InputStream dis = zip.getInputStream(zip.getEntry(name))) { dexBytes = readAll(dis); } // InputStream.readAllBytes() needs Android 13
                List<DexFile> parts = parts(dexBytes, opcodes);
                Map<Integer, List<ClassDef>> changedParts = new LinkedHashMap<>();
                for (int i = 0; i < parts.size(); i++) {
                    boolean changed = false;
                    List<ClassDef> outClasses = new ArrayList<>();
                    for (ClassDef c : parts.get(i).getClasses()) {
                        ClassDef patched = candidates.contains(c.getType()) ? patchClass(c, active, res) : null;
                        outClasses.add(patched != null ? patched : c);
                        changed |= patched != null;
                    }
                    if (changed) changedParts.put(i, outClasses);
                }
                if (changedParts.isEmpty()) continue;
                // The dex files of one container share data, so one of them cannot be replaced alone: when any part changed,
                // every part is written as its own classic dex. The extra ones take the next free classesN.dex names.
                int next = 2;
                for (int i = 0; i < parts.size(); i++) {
                    String partName = name;
                    if (i > 0) {
                        while (dexNames.contains("classes" + next + ".dex") || newDex.containsKey("classes" + next + ".dex")) next++;
                        partName = "classes" + next + ".dex";
                    }
                    Iterable<? extends ClassDef> classes = changedParts.containsKey(i) ? changedParts.get(i) : parts.get(i).getClasses();
                    newDex.put(partName, writeDex(classes, api));
                    if (changedParts.containsKey(i)) res.modifiedDex.add(partName);
                }
            }

            for (Patch p : active) {
                int required = 0;
                for (Patch.Step s : p.steps) {
                    res.hits.merge(p.id + "/" + s.name, s.hits, Integer::sum);
                    if (p.requireAny.contains(s.name)) required += s.hits;
                    if (s.hits == 0) res.log.add("no match: " + p.id + "/" + s.name);
                }
                if (!p.requireAny.isEmpty() && required == 0) {
                    res.errors.add(p.id + ": none of " + p.requireAny + " matched on this ROM");
                }
            }
            if (!res.ok()) return res;
            if (newDex.isEmpty()) { res.errors.add("nothing was modified"); return res; }

            writeJar(zip, outJar, newDex);
        }

        // verify by re-reading every method of every class of the result
        verify(outJar, opcodes, res);
        return res;
    }

    /** Dex 041 files are containers: several dex files back to back, each with its own header. Older files hold exactly one. */
    static List<DexFile> parts(byte[] b, Opcodes opcodes) {
        List<DexFile> out = new ArrayList<>();
        if (b.length < 8 || b[4] != '0' || b[5] != '4' || b[6] < '1') {
            out.add(new DexBackedDexFile(opcodes, b));
            return out;
        }
        java.nio.ByteBuffer le = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int off = 0; off < b.length; ) {
            out.add(new DexBackedDexFile(opcodes, b, 0, true, off) {});
            int size = le.getInt(off + 32); // header_item.file_size
            if (size <= 0 || size > b.length - off) throw new IllegalStateException("bad dex container: part size " + size + " at " + off);
            off += size;
        }
        return out;
    }

    private static byte[] writeDex(Iterable<? extends ClassDef> classes, int api) throws IOException {
        DexPool pool = new DexPool(Opcodes.forApi(Math.min(api, 34)));
        for (ClassDef c : classes) pool.internClass(c);
        MemoryDataStore store = new MemoryDataStore();
        pool.writeTo(store);
        return java.util.Arrays.copyOf(store.getBuffer(), store.getSize());
    }

    private static ClassDef patchClass(ClassDef c, List<Patch> active, Result res) {
        List<Method> direct = new ArrayList<>();
        List<Method> virt = new ArrayList<>();
        boolean changed = false;
        for (Method m : c.getDirectMethods()) { Method n = patchMethod(c, m, active, res); direct.add(n == null ? m : n); changed |= n != null; }
        for (Method m : c.getVirtualMethods()) { Method n = patchMethod(c, m, active, res); virt.add(n == null ? m : n); changed |= n != null; }
        if (!changed) return null;
        return new ImmutableClassDef(c.getType(), c.getAccessFlags(), c.getSuperclass(), c.getInterfaces(),
                c.getSourceFile(), c.getAnnotations(), c.getStaticFields(), c.getInstanceFields(), direct, virt);
    }

    private static Method patchMethod(ClassDef c, Method m, List<Patch> active, Result res) {
        MethodImplementation impl = m.getImplementation();
        if (impl == null) return null;
        MethodImplementation cur = impl;
        boolean changed = false;
        for (Patch p : active) {
            for (Patch.Step s : p.steps) {
                if (!s.classes.contains(c.getType()) || !s.action.matches(m)) continue;
                MethodImplementation r;
                try {
                    r = s.action.apply(m, cur);
                } catch (RuntimeException ex) {
                    res.errors.add(p.id + "/" + s.name + ": " + ex.getMessage());
                    continue;
                }
                if (r != null) {
                    cur = r;
                    changed = true;
                    s.hits++;
                    res.log.add("patched " + p.id + "/" + s.name + " -> " + c.getType() + "->" + m.getName() + "  [" + s.action.describe() + "]");
                }
            }
        }
        if (!changed) return null;
        return new ImmutableMethod(m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), cur);
    }

    // ---- jar writing -------------------------------------------------------------------------

    private static final class Counting extends java.io.FilterOutputStream {
        long count;
        Counting(java.io.OutputStream o) { super(o); }
        @Override public void write(int b) throws IOException { out.write(b); count++; }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
    }

    private static void writeJar(ZipFile in, File out, Map<String, byte[]> replaced) throws IOException {
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
             Counting cnt = new Counting(new java.io.BufferedOutputStream(fos));
             ZipOutputStream zos = new ZipOutputStream(cnt)) {
            List<ZipEntry> entries = new ArrayList<>(java.util.Collections.list(in.entries()));
            for (String name : replaced.keySet()) {
                if (in.getEntry(name) != null) continue;
                ZipEntry added = in.getEntry("classes.dex"); // same storage method and time as the original dex
                ZipEntry named = new ZipEntry(name);
                named.setMethod(added.getMethod());
                if (added.getTime() != -1) named.setTime(added.getTime());
                entries.add(named);
            }
            for (ZipEntry src : entries) {
                byte[] data = replaced.get(src.getName());
                if (data == null) data = readAll(in.getInputStream(src));
                boolean stored = src.getMethod() == ZipEntry.STORED;
                ZipEntry dst = new ZipEntry(src.getName());
                if (src.getTime() != -1) dst.setTime(src.getTime());
                if (stored) {
                    dst.setMethod(ZipEntry.STORED);
                    dst.setSize(data.length);
                    dst.setCompressedSize(data.length);
                    CRC32 crc = new CRC32();
                    crc.update(data);
                    dst.setCrc(crc.getValue());
                    long dataStart = cnt.count + 30 + dst.getName().getBytes("UTF-8").length;
                    int pad = (int) ((4 - (dataStart % 4)) % 4);
                    if (pad != 0) {
                        int len = pad + 4; // extra header is 4 bytes; pad via the payload
                        byte[] extra = new byte[len];
                        extra[0] = (byte) 0x35; extra[1] = (byte) 0xd9; // zipalign's padding field id 0xd935
                        extra[2] = (byte) (len - 4); extra[3] = 0;
                        dst.setExtra(extra);
                    }
                } else {
                    dst.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(dst);
                zos.write(data);
                zos.closeEntry();
            }
        }
    }

    static byte[] readAll(InputStream is) throws IOException {
        try (InputStream in = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    // ---- verification ------------------------------------------------------------------------

    private static void verify(File jar, Opcodes opcodes, Result res) throws IOException {
        try (ZipFile zip = new ZipFile(jar)) {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName();
                if (!DEX.matcher(n).matches()) continue;
                int classes = 0, methods = 0;
                List<ClassDef> all = new ArrayList<>();
                for (DexFile dex : parts(readAll(zip.getInputStream(zip.getEntry(n))), opcodes)) all.addAll(dex.getClasses());
                for (ClassDef c : all) {
                    classes++;
                    for (Method m : c.getMethods()) {
                        methods++;
                        MethodImplementation i = m.getImplementation();
                        if (i != null) for (Object ins : i.getInstructions()) { /* force decode */ }
                    }
                }
                res.log.add("verified " + n + ": " + classes + " classes, " + methods + " methods");
            }
        } catch (RuntimeException ex) {
            res.errors.add("verification failed: " + ex);
        }
    }
}
