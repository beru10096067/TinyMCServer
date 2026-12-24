package tinymemo;

import java.util.Optional;

/** 外から呼べないメンバーを読むための窓口。Patcher が実装を足す */
public final class Accessors {
    public interface Poi {
        Optional<?> tiny$load(long section);
        Object tiny$height();
    }
    public interface Entities { Object tiny$entities(); }
    public interface Sections { Object tiny$sections(); }
}
