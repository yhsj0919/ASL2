package dev.asl.ng.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Session lifecycle for callers that serialize requests and process callbacks on one thread. */
public final class SpaceSessions<T> {
    public enum State { ABSENT, ACTIVE, STOPPING }

    private record Entry<T>(T session, State state) {}
    private final Map<LinuxSpace.Id, Entry<T>> entries = new HashMap<>();

    public T find(LinuxSpace.Id space) {
        Entry<T> entry = entries.get(space);
        return entry == null ? null : entry.session();
    }

    public State state(LinuxSpace.Id space) {
        Entry<T> entry = entries.get(space);
        return entry == null ? State.ABSENT : entry.state();
    }

    public T getOrCreate(LinuxSpace.Id space, Supplier<T> factory) {
        return entries.computeIfAbsent(space, unused -> new Entry<>(factory.get(), State.ACTIVE)).session();
    }

    public boolean requestStop(LinuxSpace.Id space, T session) {
        Entry<T> entry = entries.get(space);
        if (entry == null || entry.session() != session || entry.state() != State.ACTIVE) return false;
        entries.put(space, new Entry<>(session, State.STOPPING));
        return true;
    }

    public boolean exited(LinuxSpace.Id space, T session) {
        Entry<T> entry = entries.get(space);
        if (entry == null || entry.session() != session) return false;
        entries.remove(space);
        return true;
    }
}
