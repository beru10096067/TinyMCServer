package tinymemo;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.function.Supplier;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * 「まわりが変わっていなければ、同じ計算を繰り返さない」ための書き換え。
 *
 * サーバーのクラスが読み込まれるとき（Mixin 適用後）に呼ばれ、決まったメソッドの入口と出口に {@link Memo} の呼び出しを足す。
 * 省略が正しいのは元の処理が分かっている場合だけなので、結果に関わるメソッドの指紋を guards.txt と比べ、
 * 1つでも違えば（Mod が手を加えていれば）その省略は使わない。
 */
public final class Patcher {
    private static final String M = "tinymemo/Memo", COUNT = "tinymemo/Count", SLOT = "tinymemo/Slot";

    /** 省略の名前 → 前提になる省略（ver は区画の変更番号） */
    private static final Map<String, List<String>> FEATURES = new LinkedHashMap<>();
    static {
        FEATURES.put("ver", List.of());
        FEATURES.put("fluid", List.of("ver"));
        FEATURES.put("collide", List.of("ver"));
        FEATURES.put("blockentity", List.of("ver"));
        FEATURES.put("entities", List.of("ver"));
        FEATURES.put("poi", List.of("ver"));
        FEATURES.put("spawn", List.of("ver"));
        FEATURES.put("sync", List.of());
    }

    /** クラス → 省略 → メソッド（"*" はクラス全体） → 指紋 */
    private static final Map<String, Map<String, Map<String, String>>> GUARDS = new HashMap<>();
    private static final Map<String, Integer> missing = new HashMap<>();
    private static final Set<String> broken = new HashSet<>(), passed = new HashSet<>();
    private static final boolean PRINT = Boolean.getBoolean("tiny.memo.print");
    private static Class<?> on;
    private static ClassLoader game;

    private static native Class<?> define(ClassLoader loader, String name, byte[] code);
    /** loader の Minecraft モジュールから、後から足したクラスを見えるようにする */
    private static native boolean link(ClassLoader loader, String pkg, Module to);

    /** 書き換え対象のクラス名（改行区切り） */
    public static String targets() throws IOException {
        for (String line : new String(read("/guards.txt")).split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.trim().split(" ");
            GUARDS.computeIfAbsent(f[1], k -> new LinkedHashMap<>()).computeIfAbsent(f[0], k -> new LinkedHashMap<>())
                .put(f[2], f.length > 3 ? f[3] : "");
        }
        GUARDS.values().forEach(g -> g.keySet().forEach(f -> missing.merge(f, 1, Integer::sum)));
        return String.join("\n", GUARDS.keySet());
    }

    private static byte[] read(String path) throws IOException {
        try (InputStream in = Patcher.class.getResourceAsStream(path)) {
            return in.readAllBytes();
        }
    }

    /** 書き換えたクラスを返す。書き換えないなら null */
    public static synchronized byte[] transform(ClassLoader loader, String name, byte[] code) throws Exception {
        Map<String, Map<String, String>> guards = GUARDS.remove(name);
        if (guards == null) return null;
        ClassNode c = new ClassNode();
        new ClassReader(code).accept(c, 0);
        if (game == null) prepare(loader);
        if (loader != game) {
            guards.keySet().forEach(f -> reject(f, name));
            return null;
        }
        boolean changed = false;
        for (var e : guards.entrySet()) {
            String feature = e.getKey(), diff = differs(c, feature, e.getValue());
            if (diff != null) {
                reject(feature, name + "." + diff);
                continue;
            }
            changed |= patch(c, feature);
            if (missing.merge(feature, -1, Integer::sum) == 0) passed.add(feature);
        }
        byte[] out = null;
        if (changed) {
            ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            c.accept(w);
            out = w.toByteArray();
        }
        enable();
        return out;
    }

    private static void prepare(ClassLoader loader) throws Exception {
        for (String n : new String(read("/runtime.txt")).split("\n")) {
            Class<?> k = define(loader, n, read("/runtime/" + n + ".class"));
            if (n.endsWith("/On")) on = k;
        }
        if (!link(loader, "net/minecraft/world/level", on.getModule())) throw new IllegalStateException("module");
        game = loader;
    }

    private static void reject(String feature, String why) {
        if (broken.add(feature)) say(feature + " は使わない（" + why + " が既知の内容と違う）");
    }

    private static void enable() throws Exception {
        for (var f : FEATURES.entrySet()) {
            if (!passed.contains(f.getKey()) || broken.contains(f.getKey()) || !passed.containsAll(f.getValue())) continue;
            passed.remove(f.getKey());
            var field = on.getDeclaredField(f.getKey().replace("blockentity", "blockEntity"));
            field.setAccessible(true);
            field.setBoolean(null, true);
            if (f.getKey().equals("ver")) { passed.add("ver"); continue; }
            say(f.getKey() + " を使う");
        }
    }

    private static void say(String s) {
        System.out.println("[Tiny] memo: " + s);
    }

    // ---- 指紋 ----

    private static String differs(ClassNode c, String feature, Map<String, String> want) {
        String bad = null;
        for (var e : want.entrySet()) {
            String has = fingerprint(c, e.getKey());
            if (PRINT) say("guard " + feature + " " + c.name + " " + e.getKey() + " " + has);
            boolean ok = e.getValue().equals("-") ? !has.equals("none") : List.of(e.getValue().split(",")).contains(has);
            if (!ok && bad == null) bad = e.getKey() + " " + has;
        }
        return PRINT ? null : bad;
    }

    private static String fingerprint(ClassNode c, String method) {
        if (method.equals("writers")) return writers(c) == null ? "none" : "ok";
        List<String> all = new ArrayList<>();
        for (MethodNode m : c.methods) if (method.equals("*") || method.equals(m.name) || method.equals(m.name + m.desc)) all.add(text(m));
        if (all.isEmpty()) return "none";
        Collections.sort(all);
        long h = 0xcbf29ce484222325L;
        for (String s : all) for (int i = 0; i < s.length(); i++) h = (h ^ s.charAt(i)) * 0x100000001b3L;
        return Long.toHexString(h);
    }

    /** 行番号やフレームを除いた、命令の並び */
    private static String text(MethodNode m) {
        StringBuilder b = new StringBuilder(m.name).append(m.desc);
        Map<LabelNode, Integer> labels = new HashMap<>();
        for (AbstractInsnNode i : m.instructions) if (i instanceof LabelNode l) {
            AbstractInsnNode n = i;
            while (n != null && n.getOpcode() < 0) n = n.getNext();
            labels.put(l, n == null ? -1 : at(m, n));
        }
        for (AbstractInsnNode i : m.instructions) {
            if (i.getOpcode() < 0) continue;
            b.append('\n').append(i.getOpcode());
            if (i instanceof VarInsnNode v) b.append(' ').append(v.var);
            else if (i instanceof IntInsnNode v) b.append(' ').append(v.operand);
            else if (i instanceof IincInsnNode v) b.append(' ').append(v.var).append(' ').append(v.incr);
            else if (i instanceof TypeInsnNode v) b.append(' ').append(v.desc);
            else if (i instanceof LdcInsnNode v) b.append(' ').append(v.cst);
            else if (i instanceof FieldInsnNode v) b.append(' ').append(v.owner).append('.').append(v.name).append(v.desc);
            else if (i instanceof MethodInsnNode v) b.append(' ').append(v.owner).append('.').append(v.name).append(v.desc);
            else if (i instanceof InvokeDynamicInsnNode v) b.append(' ').append(v.name).append(v.desc).append(v.bsm).append(Arrays.toString(v.bsmArgs));
            else if (i instanceof JumpInsnNode v) b.append(' ').append(labels.get(v.label));
            else if (i instanceof MultiANewArrayInsnNode v) b.append(' ').append(v.desc).append(v.dims);
            else if (i instanceof TableSwitchInsnNode v) { b.append(v.min).append(labels.get(v.dflt)); v.labels.forEach(l -> b.append(' ').append(labels.get(l))); }
            else if (i instanceof LookupSwitchInsnNode v) { b.append(v.keys).append(labels.get(v.dflt)); v.labels.forEach(l -> b.append(' ').append(labels.get(l))); }
        }
        for (TryCatchBlockNode t : m.tryCatchBlocks) b.append("\ntry ").append(labels.get(t.start)).append(' ').append(labels.get(t.end)).append(' ').append(labels.get(t.handler)).append(t.type);
        // Mixin が付ける通し番号は、一緒に入れた Mod によって変わる
        return b.toString().replaceAll("\\$[a-z]{3}\\d{3}\\$", "\\$");
    }

    private static final String BITS = "net/minecraft/util/BitStorage", DATA = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;";

    /** 区画の中身を書き換えるメソッド（Mod が足したものも含む）。中身を外に渡すメソッドが足されていれば、追い切れないので null */
    private static List<MethodNode> writers(ClassNode c) {
        List<MethodNode> all = new ArrayList<>();
        for (MethodNode m : c.methods) {
            boolean leaks = m.desc.endsWith(")" + DATA) || m.desc.endsWith(")L" + BITS + ";");
            if (leaks && !m.name.equals("m_188051_")) return null;
            if ((m.access & Opcodes.ACC_STATIC) != 0 || m.name.equals("<init>")) continue;
            for (AbstractInsnNode i : m.instructions) {
                if (i instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.desc.equals(DATA)
                    || i instanceof MethodInsnNode v && v.owner.equals(BITS) && (v.name.equals("m_13516_") || v.name.equals("m_13524_"))) {
                    all.add(m);
                    break;
                }
            }
        }
        return all.stream().map(m -> m.name).toList().containsAll(List.of("m_63096_", "m_63132_", "m_63118_")) ? all : null;
    }

    private static int at(MethodNode m, AbstractInsnNode to) {
        int n = 0;
        for (AbstractInsnNode i = m.instructions.getFirst(); i != to; i = i.getNext()) if (i.getOpcode() >= 0) n++;
        return n;
    }

    // ---- 書き換え ----

    private static final String ENTITY = "net/minecraft/world/entity/Entity", LEVEL = "net/minecraft/world/level/Level",
        AABB = "net/minecraft/world/phys/AABB", VEC = "net/minecraft/world/phys/Vec3", CHUNK = "net/minecraft/world/level/chunk/LevelChunk",
        POS = "net/minecraft/core/BlockPos", STATE = "net/minecraft/world/level/block/state/BlockState";
    private static final String FLUID = "updateFluidHeightAndDoFluidPushing(Ljava/util/function/Predicate;)V";

    private static boolean patch(ClassNode c, String feature) {
        String simple = c.name.substring(c.name.lastIndexOf('/') + 1);
        switch (feature + " " + simple) {
            case "ver PalettedContainer" -> {
                count(c);
                for (MethodNode m : writers(c)) {
                    InsnList i = new InsnList();
                    i.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    i.add(new InsnNode(Opcodes.DUP));
                    i.add(new FieldInsnNode(Opcodes.GETFIELD, c.name, "tiny$n", "I"));
                    i.add(new InsnNode(Opcodes.ICONST_1));
                    i.add(new InsnNode(Opcodes.IADD));
                    i.add(new FieldInsnNode(Opcodes.PUTFIELD, c.name, "tiny$n", "I"));
                    m.instructions.insert(i);
                }
            }
            case "ver LevelChunkSection" -> slot(c);
            case "ver LevelChunk" -> method(c, "m_62913_").instructions.insert(call("chunkLoaded", "()V"));
            case "ver MinecraftServer" -> method(c, "m_130011_").instructions.insert(call("serverThread", "()V"));
            case "fluid Entity" -> {
                slot(c);
                MethodNode m = method(c, FLUID);
                LabelNode go = new LabelNode();
                String map = "Lit/unimi/dsi/fastutil/objects/Object2DoubleMap;";
                InsnList i = self(c, "f_19853_", "L" + LEVEL + ";", "f_19828_", "L" + AABB + ";", "forgeFluidTypeHeight", map);
                i.add(call("dry", "(L" + ENTITY + ";L" + LEVEL + ";L" + AABB + ";" + map + ")Z"));
                i.add(new JumpInsnNode(Opcodes.IFEQ, go));
                i.add(new InsnNode(Opcodes.RETURN));
                i.add(go);
                i.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
                before(m, Opcodes.RETURN, () -> {
                    InsnList r = self(c, "forgeFluidTypeHeight", map);
                    r.add(call("dryCheck", "(L" + ENTITY + ";" + map + ")V"));
                    return r;
                });
                m.instructions.insert(i);
            }
            case "collide Entity" -> {
                slot(c);
                MethodNode m = method(c, "m_198894_");
                LabelNode go = new LabelNode();
                InsnList i = new InsnList();
                for (int a = 0; a < 5; a++) i.add(new VarInsnNode(Opcodes.ALOAD, a));
                i.add(call("move", m.desc));
                i.add(new InsnNode(Opcodes.DUP));
                i.add(new JumpInsnNode(Opcodes.IFNULL, go));
                i.add(new InsnNode(Opcodes.ARETURN));
                i.add(go);
                i.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[]{VEC}));
                i.add(new InsnNode(Opcodes.POP));
                before(m, Opcodes.ARETURN, () -> {
                    InsnList r = new InsnList();
                    r.add(new InsnNode(Opcodes.DUP));
                    r.add(call("moved", "(L" + VEC + ";)V"));
                    return r;
                });
                m.instructions.insert(i);
            }
            case "entities Entity" -> redirect(method(c, "m_20272_"), LEVEL, "m_183134_", "noneSolid", false);
            case "entities EntitySection" -> {
                count(c);
                String arg = "(L" + COUNT + ";Ljava/lang/Object;";
                InsnList i = new InsnList();
                i.add(new VarInsnNode(Opcodes.ALOAD, 0));
                i.add(new VarInsnNode(Opcodes.ALOAD, 1));
                i.add(call("added", arg + ")V"));
                method(c, "m_188346_").instructions.insert(i);
                before(method(c, "m_188355_"), Opcodes.IRETURN, () -> {
                    InsnList r = new InsnList();
                    r.add(new InsnNode(Opcodes.DUP));
                    r.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    r.add(new VarInsnNode(Opcodes.ALOAD, 1));
                    r.add(call("removed", "(ZL" + COUNT + ";Ljava/lang/Object;)V"));
                    return r;
                });
            }
            case "entities Level" -> {
                MethodNode m = accessor(c, "tinymemo/Accessors$Entities", "tiny$entities", "()Ljava/lang/Object;");
                m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
                m.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, c.name, "m_142646_", "()Lnet/minecraft/world/level/entity/LevelEntityGetter;", false));
                m.instructions.add(new InsnNode(Opcodes.ARETURN));
            }
            case "entities LevelEntityGetterAdapter" -> {
                MethodNode m = accessor(c, "tinymemo/Accessors$Sections", "tiny$sections", "()Ljava/lang/Object;");
                m.instructions.add(own(c, "f_156941_", "Lnet/minecraft/world/level/entity/EntitySectionStorage;"));
                m.instructions.add(new InsnNode(Opcodes.ARETURN));
            }
            case "blockentity LevelChunk$BoundTickingBlockEntity" -> {
                slot(c);
                redirect(method(c, "m_142224_"), CHUNK, "m_8055_", "tickerState", true);
            }
            case "poi SectionStorage" -> {
                slot(c);
                for (String n : List.of("m_63827_", "m_63801_"))
                    redirect(method(c, n), "it/unimi/dsi/fastutil/longs/Long2ObjectMap", "put", "poiPut", true);
                MethodNode m = accessor(c, "tinymemo/Accessors$Poi", "tiny$load", "(J)Ljava/util/Optional;");
                m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
                m.instructions.add(new VarInsnNode(Opcodes.LLOAD, 1));
                m.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, c.name, "m_63823_", "(J)Ljava/util/Optional;", false));
                m.instructions.add(new InsnNode(Opcodes.ARETURN));
                m = accessor(c, "tinymemo/Accessors$Poi", "tiny$height", "()Ljava/lang/Object;");
                m.instructions.add(own(c, "f_156618_", "Lnet/minecraft/world/level/LevelHeightAccessor;"));
                m.instructions.add(new InsnNode(Opcodes.ARETURN));
            }
            case "poi PoiManager" -> {
                MethodNode m = method(c, "m_27117_");
                LabelNode go = new LabelNode();
                InsnList i = new InsnList();
                for (int a = 0; a < 4; a++) i.add(new VarInsnNode(Opcodes.ALOAD, a));
                i.add(call("poiInChunk", "(L" + c.name + ";" + m.desc.substring(1)));
                i.add(new InsnNode(Opcodes.DUP));
                i.add(new JumpInsnNode(Opcodes.IFNULL, go));
                i.add(new InsnNode(Opcodes.ARETURN));
                i.add(go);
                i.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/util/stream/Stream"}));
                i.add(new InsnNode(Opcodes.POP));
                m.instructions.insert(i);
            }
            case "spawn NaturalSpawner" -> {
                MethodNode m = method(c, "m_186524_");
                redirect(m, "net/minecraft/world/level/NaturalSpawner$ChunkGetter", "m_47103_", "spawnChunk", false);
                before(m, Opcodes.ARETURN, () -> {
                    InsnList r = new InsnList();
                    r.add(call("spawnReset", "()V"));
                    return r;
                });
                m.instructions.insert(call("spawnReset", "()V"));
            }
            case "sync SynchedEntityData" -> {
                // 項目の表はコンストラクタ内の define でしか増えないので、読むたびの鍵は要らない
                MethodNode m = method(c, "m_135379_");
                m.tryCatchBlocks.clear();
                if (m.localVariables != null) m.localVariables.clear();
                m.instructions.clear();
                m.instructions.add(own(c, "f_135345_", "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;"));
                m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
                m.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/network/syncher/EntityDataAccessor", "m_135015_", "()I", false));
                m.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "it/unimi/dsi/fastutil/ints/Int2ObjectMap", "get", "(I)Ljava/lang/Object;", true));
                m.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, c.name + "$DataItem"));
                m.instructions.add(new InsnNode(Opcodes.ARETURN));
            }
            default -> { return false; }
        }
        return true;
    }

    private static MethodNode method(ClassNode c, String n) {
        for (MethodNode m : c.methods) if ((m.access & Opcodes.ACC_BRIDGE) == 0 && (n.equals(m.name) || n.equals(m.name + m.desc))) return m;
        throw new NoSuchElementException(c.name + "." + n);
    }

    private static MethodInsnNode call(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, M, name, desc, false);
    }

    /** this と、this の各フィールド（名前と型の組）を積む */
    private static InsnList self(ClassNode c, String... fields) {
        InsnList l = new InsnList();
        l.add(new VarInsnNode(Opcodes.ALOAD, 0));
        for (int i = 0; i < fields.length; i += 2) l.add(own(c, fields[i], fields[i + 1]));
        return l;
    }

    private static InsnList own(ClassNode c, String field, String desc) {
        InsnList l = new InsnList();
        l.add(new VarInsnNode(Opcodes.ALOAD, 0));
        l.add(new FieldInsnNode(Opcodes.GETFIELD, c.name, field, desc));
        return l;
    }

    /** opcode の命令（return）の直前すべてに差し込む */
    private static void before(MethodNode m, int opcode, Supplier<InsnList> what) {
        for (AbstractInsnNode i : m.instructions.toArray()) if (i.getOpcode() == opcode) m.instructions.insertBefore(i, what.get());
    }

    private static MethodNode accessor(ClassNode c, String itf, String name, String desc) {
        if (!c.interfaces.contains(itf)) c.interfaces.add(itf);
        MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
        c.methods.add(m);
        return m;
    }

    private static void field(ClassNode c, String itf, String desc, int load, int ret) {
        if (c.interfaces.contains(itf)) return;
        c.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_TRANSIENT, "tiny$n", desc, null, null));
        MethodNode g = accessor(c, itf, "tiny$get", "()" + desc);
        g.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        g.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, c.name, "tiny$n", desc));
        g.instructions.add(new InsnNode(ret));
        MethodNode s = accessor(c, itf, "tiny$set", "(" + desc + ")V");
        s.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        s.instructions.add(new VarInsnNode(load, 1));
        s.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, c.name, "tiny$n", desc));
        s.instructions.add(new InsnNode(Opcodes.RETURN));
    }

    private static void count(ClassNode c) { field(c, COUNT, "I", Opcodes.ILOAD, Opcodes.IRETURN); }
    private static void slot(ClassNode c) { field(c, SLOT, "Ljava/lang/Object;", Opcodes.ALOAD, Opcodes.ARETURN); }

    /** owner.name の呼び出しを、同じ引数（self なら最後に this も）を取る Memo の静的メソッドに替える */
    private static void redirect(MethodNode m, String owner, String name, String to, boolean self) {
        int n = 0;
        for (AbstractInsnNode i : m.instructions.toArray()) if (i instanceof MethodInsnNode v && v.owner.equals(owner) && v.name.equals(name)) {
            String desc = "(L" + owner + ";" + v.desc.substring(1);
            if (self) {
                desc = desc.replace(")", "Ljava/lang/Object;)");
                m.instructions.insertBefore(v, new VarInsnNode(Opcodes.ALOAD, 0));
            }
            m.instructions.set(v, call(to, desc));
            n++;
        }
        if (n == 0) throw new NoSuchElementException(m.name + " → " + name);
    }
}
