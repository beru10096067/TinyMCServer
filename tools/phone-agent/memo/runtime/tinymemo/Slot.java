package tinymemo;

/** 前回の結果を置く場所 */
public interface Slot {
    Object tiny$get();
    void tiny$set(Object o);
}
