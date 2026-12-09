package net.vulkanmod.render.optimization;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.ToIntFunction;

/**
 * Thread-safe canonicalizing interner backed by weak references.
 * Entries are automatically reclaimed by GC once no live caller retains them,
 * and their map slots are expunged via {@link ReferenceQueue}.
 */
public final class WeakInterner<T> {
    private final ToIntFunction<T> hasher;
    private final BiPredicate<T, T> equals;
    private final ConcurrentHashMap<Key<T>, WeakEntry<T>> entries = new ConcurrentHashMap<>();
    private final ReferenceQueue<T> referenceQueue = new ReferenceQueue<>();

    public WeakInterner() {
        this(Objects::hashCode, Objects::equals);
    }

    public WeakInterner(ToIntFunction<T> hasher, BiPredicate<T, T> equals) {
        this.hasher = Objects.requireNonNull(hasher, "hasher");
        this.equals = Objects.requireNonNull(equals, "equals");
    }

    public T intern(T value) {
        if (value == null) {
            return null;
        }

        expungeStaleEntries();

        int hash = this.hasher.applyAsInt(value);
        LookupKey<T> probe = new LookupKey<>(value, hash, this.equals);
        WeakEntry<T> existingEntry = this.entries.get(probe);
        if (existingEntry != null) {
            T existing = existingEntry.get();
            if (existing != null) {
                Reference.reachabilityFence(value);
                return existing;
            }
            this.entries.remove(existingEntry, existingEntry);
        }

        WeakEntry<T> candidate = new WeakEntry<>(value, hash, this.equals, this.referenceQueue);
        while (true) {
            WeakEntry<T> previous = this.entries.putIfAbsent(candidate, candidate);
            if (previous == null) {
                Reference.reachabilityFence(value);
                return value;
            }

            T existing = previous.get();
            if (existing != null) {
                candidate.clear();
                Reference.reachabilityFence(value);
                return existing;
            }

            this.entries.remove(previous, previous);
        }
    }

    public int expungeStaleEntries() {
        int removed = 0;
        Reference<? extends T> ref;
        while ((ref = this.referenceQueue.poll()) != null) {
            if (ref instanceof Key<?> key && this.entries.remove(key, ref)) {
                removed++;
            }
        }
        return removed;
    }

    public int size() {
        expungeStaleEntries();
        return this.entries.size();
    }

    public void clear() {
        this.entries.clear();
        while (this.referenceQueue.poll() != null) {
            // Drain stale references.
        }
    }

    private interface Key<T> {
        int hash();

        T peek();
    }

    private static final class LookupKey<T> implements Key<T> {
        private final T referent;
        private final int hash;
        private final BiPredicate<T, T> equals;

        private LookupKey(T referent, int hash, BiPredicate<T, T> equals) {
            this.referent = referent;
            this.hash = hash;
            this.equals = equals;
        }

        @Override
        public int hash() {
            return this.hash;
        }

        @Override
        public T peek() {
            return this.referent;
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof Key<?> other)) {
                return false;
            }
            if (this.hash != other.hash()) {
                return false;
            }
            Object bObj = other.peek();
            if (bObj == null) {
                return false;
            }
            @SuppressWarnings("unchecked")
            T b = (T) bObj;
            return this.equals.test(this.referent, b);
        }
    }

    private static final class WeakEntry<T> extends WeakReference<T> implements Key<T> {
        private final int hash;
        private final BiPredicate<T, T> equals;

        private WeakEntry(T referent, int hash, BiPredicate<T, T> equals, ReferenceQueue<T> queue) {
            super(referent, queue);
            this.hash = hash;
            this.equals = equals;
        }

        @Override
        public int hash() {
            return this.hash;
        }

        @Override
        public T peek() {
            return this.get();
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof Key<?> other)) {
                return false;
            }
            if (this.hash != other.hash()) {
                return false;
            }
            T a = this.get();
            Object bObj = other.peek();
            if (a == null || bObj == null) {
                return false;
            }
            @SuppressWarnings("unchecked")
            T b = (T) bObj;
            return this.equals.test(a, b);
        }
    }
}
