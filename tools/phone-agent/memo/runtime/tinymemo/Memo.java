package tinymemo;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 書き換えたサーバーのメソッドから呼ばれる。前回の結果と「使った区画の変更番号」を覚え、番号が同じ間だけ使い回す。
 * どれも 1024 回に1回は元の計算もして比べ、食い違えばその省略を止める。
 */
public final class Memo {
    private static final boolean VERIFY = Boolean.getBoolean("tiny.memo.verify");
    private static final int SAMPLE = VERIFY ? 0 : 1023;
    private static final int FLUID = 0, COLLIDE = 1, ENTITIES = 2, BLOCK_ENTITY = 3, POI = 4, SPAWN = 5;
    private static final String[] NAMES = {"fluid", "collide", "entities", "blockentity", "poi", "spawn"};
    private static final long[] hits = new long[6], calls = new long[6];
    private static final int[] wrong = new int[6];

    /** チャンクの読み込み状態が変わるたびに増える */
    private static int epoch;
    private static Thread server;

    static {
        if (VERIFY) Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // 終了時には Mod が差し替えた System.out が閉じていることがある
            var out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
            for (int i = 0; i < 6; i++) out.println("[Tiny] memo: " + NAMES[i] + " 省略 " + hits[i] + "/" + calls[i] + " 食い違い " + wrong[i]);
        }));
    }

    public static void serverThread() { server = Thread.currentThread(); }
    public static void chunkLoaded() { epoch++; }

    private static boolean onServer() { return Thread.currentThread() == server; }

    /** 省略できる場面で呼ぶ。true なら今回は元の計算もして比べる */
    private static boolean sample(int i) { return (hits[i]++ & SAMPLE) == 0; }

    private static void mismatch(int i, Object where) {
        if (!VERIFY) {
            switch (i) {
                case FLUID -> On.fluid = false;
                case COLLIDE -> On.collide = false;
                case ENTITIES -> On.entities = false;
                case BLOCK_ENTITY -> On.blockEntity = false;
                case POI -> On.poi = false;
                default -> On.spawn = false;
            }
        }
        if (wrong[i]++ < 5) System.out.println("[Tiny] memo: " + NAMES[i] + " が元の計算と食い違ったため" + (VERIFY ? "記録" : "停止") + " " + where);
    }

    // ---- 区画の変更番号 ----

    static int version(LevelChunkSection s) { return ((Count) s.m_63019_()).tiny$get(); }

    static final class OfSection {
        private int fluidAt = -1, plainAt = -1;
        private boolean fluid, plain;

        static OfSection of(LevelChunkSection s) {
            Slot slot = (Slot) s;
            OfSection o = (OfSection) slot.tiny$get();
            if (o == null) slot.tiny$set(o = new OfSection());
            return o;
        }
        /** 液体が1つでもありうるか */
        boolean fluid(LevelChunkSection s) {
            int v = version(s);
            if (v != fluidAt) {
                fluid = s.m_63019_().m_63109_(b -> !b.m_60819_().m_76178_());
                fluidAt = v;
            }
            return fluid;
        }
        /** どのブロックの当たり判定も、置かれた状態だけで決まるか */
        boolean plain(LevelChunkSection s) {
            int v = version(s);
            if (v != plainAt) {
                plain = !s.m_63019_().m_63109_(b -> !fixedShape(b));
                plainAt = v;
            }
            return plain;
        }
    }

    static class Stamp {
        private static final int MAX = 8;
        private int at = -1, n;
        private final LevelChunkSection[] sections = new LevelChunkSection[MAX];
        private final int[] versions = new int[MAX];

        boolean fresh() {
            if (at != epoch) return false;
            for (int i = 0; i < n; i++) if (version(sections[i]) != versions[i]) return false;
            return true;
        }

        /** 範囲内（両端を含む）がすべて条件を満たせば番号を控えて true。fluid なら液体が無いこと、違えば当たり判定が固定なこと */
        boolean record(Level l, int x0, int y0, int z0, int x1, int y1, int z1, boolean fluid) {
            at = -1;
            n = 0;
            if (x1 - x0 > 15 || y1 - y0 > 15 || z1 - z0 > 15) return false;
            for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                LevelChunk c = l.m_7726_().m_7131_(cx, cz);
                if (c == null) return false;
                LevelChunkSection[] all = c.m_7103_();
                int min = c.m_151560_();
                for (int sy = y0 >> 4; sy <= y1 >> 4; sy++) {
                    if (sy < min || sy - min >= all.length) continue;
                    LevelChunkSection s = all[sy - min];
                    sections[n] = s;
                    versions[n++] = version(s);
                    OfSection known = OfSection.of(s);
                    if (fluid ? !known.fluid(s) : known.plain(s)) continue;
                    for (int y = Math.max(y0, sy << 4); y <= Math.min(y1, (sy << 4) + 15); y++)
                        for (int z = Math.max(z0, cz << 4); z <= Math.min(z1, (cz << 4) + 15); z++)
                            for (int x = Math.max(x0, cx << 4); x <= Math.min(x1, (cx << 4) + 15); x++) {
                                BlockState b = s.m_62982_(x & 15, y & 15, z & 15);
                                if (fluid ? !b.m_60819_().m_76178_() : !fixedShape(b)) return false;
                            }
                }
            }
            at = epoch;
            return true;
        }
    }

    static final class OfEntity {
        final Dry dry = new Dry();
        Move last = new Move(), older = new Move();
        /** 比べる回だけ入る、計算前の液体の高さ */
        Object2DoubleMap<?> before;

        static OfEntity of(Entity e) {
            Slot slot = (Slot) e;
            OfEntity o = (OfEntity) slot.tiny$get();
            if (o == null) slot.tiny$set(o = new OfEntity());
            return o;
        }
    }

    private static int floor(double d) { return (int) Math.floor(d); }

    // ---- 水・溶岩：触れている範囲に液体が無ければ、調べ直さない ----

    static final class Dry extends Stamp {
        private int x0, y0, z0, x1, y1, z1;

        boolean is(Level l, AABB b) {
            // 範囲の取り方は元の計算と同じ（0.001 縮めた箱）
            int a = floor(b.f_82288_ + .001), c = floor(b.f_82289_ + .001), d = floor(b.f_82290_ + .001);
            int e = (int) Math.ceil(b.f_82291_ - .001) - 1, f = (int) Math.ceil(b.f_82292_ - .001) - 1, g = (int) Math.ceil(b.f_82293_ - .001) - 1;
            if (a == x0 && c == y0 && d == z0 && e == x1 && f == y1 && g == z1 && fresh()) return true;
            x0 = a; y0 = c; z0 = d; x1 = e; y1 = f; z1 = g;
            return record(l, a, c, d, e, f, g, true);
        }
    }

    public static boolean dry(Entity e, Level l, AABB box, Object2DoubleMap<?> heights) {
        if (!On.fluid || !onServer()) return false;
        calls[FLUID]++;
        OfEntity o = OfEntity.of(e);
        o.before = null;
        if (!o.dry.is(l, box)) return false;
        if (!sample(FLUID)) return true;
        o.before = copy(heights);
        return false;
    }

    private static <K> Object2DoubleMap<K> copy(Object2DoubleMap<K> m) { return new Object2DoubleOpenHashMap<>(m); }

    public static void dryCheck(Entity e, Object2DoubleMap<?> heights) {
        if (!On.fluid || !onServer()) return;
        OfEntity o = OfEntity.of(e);
        if (o.before != null && !o.before.equals(heights)) mismatch(FLUID, e);
        o.before = null;
    }

    // ---- 壁や床：同じ場所から同じ向きに動こうとして、まわりのブロックも同じなら、前回の結果を使う ----

    static final class Move extends Stamp {
        double x, y, z;
        AABB box;
        Vec3 result;

        boolean same(Vec3 m, AABB b) { return box != null && m.f_82479_ == x && m.f_82480_ == y && m.f_82481_ == z && (b == box || b.equals(box)); }

        void start(Vec3 m, AABB b) {
            result = null;
            x = m.f_82479_; y = m.f_82480_; z = m.f_82481_;
            box = b;
        }

        boolean record(Level l) {
            result = null;
            AABB b = box.m_82363_(x, y, z);
            return record(l, floor(b.f_82288_ - 1e-7) - 1, floor(b.f_82289_ - 1e-7) - 1, floor(b.f_82290_ - 1e-7) - 1,
                floor(b.f_82291_ + 1e-7) + 1, floor(b.f_82292_ + 1e-7) + 1, floor(b.f_82293_ + 1e-7) + 1, false);
        }
    }

    private static Move recording;
    private static Vec3 expected;

    public static Vec3 move(Entity e, Vec3 m, AABB box, Level l, List<VoxelShape> others) {
        if (!On.collide || !onServer()) return null;
        recording = null;
        expected = null;
        if (e == null || !others.isEmpty()) return null;
        calls[COLLIDE]++;
        if (l.m_6857_().m_187566_(e, box.m_82369_(m))) return null;
        OfEntity o = OfEntity.of(e);
        Move t = o.last.same(m, box) ? o.last : o.older.same(m, box) ? o.older : null;
        if (t == null) {
            // 2回続けて同じ動きになってから控える。動き回るものには余計な仕事をしない
            t = o.older;
            o.older = o.last;
            o.last = t;
            t.start(m, box);
            return null;
        }
        if (t.result != null && t.fresh()) {
            if (!sample(COLLIDE)) return t.result;
            expected = t.result;
            return null;
        }
        if (!STANDS_ON_FLUID.get(e.getClass()) && t.record(l)) recording = t;
        return null;
    }

    public static void moved(Vec3 result) {
        if (!On.collide || !onServer()) return;
        if (expected != null && !expected.equals(result)) mismatch(COLLIDE, expected + " / " + result);
        if (recording != null) recording.result = result;
        recording = null;
        expected = null;
    }

    static boolean fixedShape(BlockState s) {
        Block b = s.m_60734_();
        return !b.m_49967_() && VANILLA_SHAPE.get(b.getClass());
    }

    // ---- 押し合い：近くに当たり判定のあるエンティティ（ボートなど）がいなければ、探さない ----

    public static List<VoxelShape> noneSolid(Level l, Entity e, AABB box) {
        if (!On.entities || !onServer()) return l.m_183134_(e, box);
        calls[ENTITIES]++;
        if (PICKY.get(e.getClass()) || !l.getPartEntities().isEmpty() || !noneSolid(l, box)) return l.m_183134_(e, box);
        if (!sample(ENTITIES)) return List.of();
        List<VoxelShape> r = l.m_183134_(e, box);
        if (!r.isEmpty()) mismatch(ENTITIES, e);
        return r;
    }

    private static boolean noneSolid(Level l, AABB b) {
        if (!(((Accessors.Entities) l).tiny$entities() instanceof Accessors.Sections g)) return false;
        EntitySectionStorage<?> all = (EntitySectionStorage<?>) g.tiny$sections();
        // 元の検索と同じく、区画をまたいではみ出す分（横2・下4）まで見る
        int x0 = floor(b.f_82288_ - 2.1) >> 4, x1 = floor(b.f_82291_ + 2.1) >> 4, z0 = floor(b.f_82290_ - 2.1) >> 4, z1 = floor(b.f_82293_ + 2.1) >> 4;
        int y0 = floor(b.f_82289_ - 4.1) >> 4, y1 = floor(b.f_82292_ + .1) >> 4;
        for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) for (int y = y0; y <= y1; y++) {
            EntitySection<?> s = all.m_156895_(SectionPos.m_123209_(x, y, z));
            if (s != null && ((Count) s).tiny$get() > 0) return false;
        }
        return true;
    }

    public static void added(Count section, Object e) { if (SOLID.get(e.getClass())) section.tiny$set(section.tiny$get() + 1); }
    public static void removed(boolean done, Count section, Object e) { if (done && SOLID.get(e.getClass())) section.tiny$set(section.tiny$get() - 1); }

    // ---- かまどなど：足元のブロックが変わっていなければ、確認し直さない ----

    static final class OfBlockEntity {
        LevelChunkSection section;
        int version;
        BlockState state;
    }

    public static BlockState tickerState(LevelChunk c, BlockPos p, Object ticker) {
        if (!On.blockEntity || !onServer()) return c.m_8055_(p);
        calls[BLOCK_ENTITY]++;
        OfBlockEntity o = (OfBlockEntity) ((Slot) ticker).tiny$get();
        if (o != null && version(o.section) == o.version) {
            if (sample(BLOCK_ENTITY) && c.m_8055_(p) != o.state) {
                mismatch(BLOCK_ENTITY, p);
                return c.m_8055_(p);
            }
            return o.state;
        }
        BlockState s = c.m_8055_(p);
        int i = c.m_151564_(p.m_123342_());
        LevelChunkSection[] all = c.m_7103_();
        if (i >= 0 && i < all.length) {
            if (o == null) ((Slot) ticker).tiny$set(o = new OfBlockEntity());
            o.section = all[i];
            o.version = version(all[i]);
            o.state = s;
        }
        return s;
    }

    // ---- 村人の探し物：チャンクごとの空でない区画の一覧を覚える ----

    @SuppressWarnings("unchecked")
    private static Long2ObjectOpenHashMap<Object[]> columns(Object storage) {
        Slot slot = (Slot) storage;
        var m = (Long2ObjectOpenHashMap<Object[]>) slot.tiny$get();
        if (m == null) slot.tiny$set(m = new Long2ObjectOpenHashMap<>());
        return m;
    }

    public static Object poiPut(Long2ObjectMap<Object> m, long section, Object v, Object storage) {
        Object old = m.put(section, v);
        columns(storage).remove(ChunkPos.m_45589_(SectionPos.m_123213_(section), SectionPos.m_123230_(section)));
        return old;
    }

    private static Object[] column(Accessors.Poi s, ChunkPos c) {
        LevelHeightAccessor h = (LevelHeightAccessor) s.tiny$height();
        List<Object> l = new ArrayList<>();
        for (int y = h.m_151560_(); y < h.m_151561_(); y++) s.tiny$load(SectionPos.m_123209_(c.f_45578_, y, c.f_45579_)).ifPresent(l::add);
        return l.toArray();
    }

    public static Stream<PoiRecord> poiInChunk(PoiManager manager, Predicate<Holder<PoiType>> type, ChunkPos c, PoiManager.Occupancy occupancy) {
        if (!On.poi || !onServer()) return null;
        calls[POI]++;
        var columns = columns(manager);
        long key = c.m_45588_();
        Object[] known = columns.get(key);
        if (known == null) columns.put(key, known = column((Accessors.Poi) manager, c));
        else if (sample(POI) && !Arrays.equals(known, column((Accessors.Poi) manager, c))) {
            mismatch(POI, c);
            return null;
        }
        return known.length == 0 ? Stream.empty() : Arrays.stream(known).flatMap(s -> ((PoiSection) s).m_27304_(type, occupancy));
    }

    // ---- 自然発生の数え上げ：1回の数え上げの中で、同じチャンクを探し直さない ----

    private static final long[] spawnKeys = new long[256];
    private static final LevelChunk[] spawnChunks = new LevelChunk[256];

    public static void spawnReset() { if (onServer()) Arrays.fill(spawnChunks, null); }

    public static void spawnChunk(NaturalSpawner.ChunkGetter g, long key, Consumer<LevelChunk> then) {
        if (!On.spawn || !onServer()) {
            g.m_47103_(key, then);
            return;
        }
        calls[SPAWN]++;
        int i = (int) (key & 15 | (key >> 32 & 15) << 4);
        LevelChunk c = spawnChunks[i];
        if (c != null && spawnKeys[i] == key) {
            if (sample(SPAWN)) g.m_47103_(key, x -> { if (x != c) mismatch(SPAWN, key); });
            then.accept(c);
            return;
        }
        g.m_47103_(key, x -> {
            spawnChunks[i] = x;
            spawnKeys[i] = key;
            then.accept(x);
        });
    }

    // ---- Mod のクラスが、元の計算の前提を変えているか ----

    /** c から base の手前までのどこかで、そのメソッドを作り直しているか。調べられないクラスは「作り直している」とみなす */
    private static boolean overrides(Class<?> c, Class<?> base, String... names) {
        try {
            for (Class<?> k = c; k != null && k != base; k = k.getSuperclass())
                for (var m : k.getDeclaredMethods()) if (Arrays.asList(names).contains(m.getName())) return true;
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private static ClassValue<Boolean> overriding(Class<?> base, String name) {
        return new ClassValue<>() {
            @Override protected Boolean computeValue(Class<?> c) { return overrides(c, base, name); }
        };
    }

    private static final ClassValue<Boolean> SOLID = overriding(Entity.class, "m_5829_");
    private static final ClassValue<Boolean> PICKY = overriding(Entity.class, "m_7337_");
    private static final ClassValue<Boolean> STANDS_ON_FLUID = overriding(LivingEntity.class, "m_203441_");

    /** Mod のブロックは、当たり判定を計算するメソッドを持たないときだけ対象にする */
    private static final ClassValue<Boolean> VANILLA_SHAPE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> c) {
            try {
                for (Class<?> k = c; k != null && !k.getName().startsWith("net.minecraft."); k = k.getSuperclass())
                    for (var m : k.getDeclaredMethods()) if (m.getName().equals("m_5939_") || m.getName().equals("m_5940_")) return false;
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    };
}
