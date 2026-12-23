package com.koper.koper_lib.compat.create;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.RandomAccess;

// Flywheel keeps every SimpleDynamicVisual in an ArrayList and drops one with remove(Object): a scan of the whole
// list per visual. a chunk of chests unloading while the owner flew through ~115k of them turned that into
// 80 ms frames twice a second (2026-12-17). order means nothing to Flywheel (it only splits the list across
// workers), so removal swaps the last element into the hole and an identity index finds it in O(1)
public final class IndexedVisualList<E> extends AbstractList<E> implements RandomAccess {
    private final ArrayList<E> items = new ArrayList<>();
    private final Reference2IntOpenHashMap<E> index = new Reference2IntOpenHashMap<>();

    public IndexedVisualList() { index.defaultReturnValue(-1); }

    @Override public E get(int i) { return items.get(i); }
    @Override public int size() { return items.size(); }

    @Override
    public boolean add(E e) {
        if (index.containsKey(e)) return false;   // Flywheel adds a visual once; a second copy could never be removed
        index.put(e, items.size());
        items.add(e);
        modCount++;
        return true;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean remove(Object o) {
        int at = index.removeInt((E) o);
        if (at < 0) return false;
        E last = items.remove(items.size() - 1);
        if (at < items.size()) {
            items.set(at, last);
            index.put(last, at);
        }
        modCount++;
        return true;
    }

    @Override
    public E remove(int i) {
        E e = items.get(i);
        remove(e);
        return e;
    }

    @Override
    public E set(int i, E e) {
        E old = items.set(i, e);
        index.removeInt(old);
        index.put(e, i);
        return old;
    }

    @Override public boolean contains(Object o) { return index.containsKey(o); }
    @Override public int indexOf(Object o) { return index.getInt(o); }

    @Override
    public void clear() {
        items.clear();
        index.clear();
        modCount++;
    }
}
