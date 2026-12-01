package com.subhub.app.fullaccess;

import java.util.HashSet;
import java.util.Set;

/** Volatile rules for exactly one local Accessibility session and one consent generation. */
final class LaunchBlockLedger {
    record Grant(String identity, String generation, long epoch) { }
    private Object owner;
    private Grant grant;
    private final Set<String> blocked = new HashSet<>();

    synchronized void attach(Object next) {
        if (owner == next) return;
        clear();
        owner = next;
    }

    synchronized void detach(Object expected) {
        if (owner == expected) attach(null);
    }

    synchronized void clear() {
        blocked.clear();
        grant = null;
    }

    synchronized void retirePair(String identity, String generation) {
        if (grant != null && identity.equals(grant.identity()) && generation.equals(grant.generation())) clear();
    }

    synchronized Object owner() { return owner; }

    synchronized boolean hasRules(Object expected) { return owner == expected && !blocked.isEmpty(); }

    synchronized boolean set(Object expected, Grant active, String app, boolean block) {
        if (owner == null || owner != expected || active.epoch() <= 0) return false;
        if (!active.equals(grant)) {
            clear();
            grant = active;
        }
        if (!block) blocked.remove(app);
        else if (!blocked.contains(app) && blocked.size() >= 128) return false;
        else blocked.add(app);
        return true;
    }

    synchronized Grant rule(Object expected, String app) {
        return owner != null && owner == expected && blocked.contains(app) ? grant : null;
    }
}
