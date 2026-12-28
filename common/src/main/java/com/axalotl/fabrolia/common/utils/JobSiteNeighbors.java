package com.axalotl.fabrolia.common.utils;

import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicLong;

/** A sensor snapshot can carry its own negative rival proof until its membership is edited. */
public final class JobSiteNeighbors extends AbstractList<LivingEntity> implements RandomAccess {
    private record Negative(GlobalPos site, long generation) {}

    private static final AtomicLong JOB_SITES = new AtomicLong();
    private final ArrayList<LivingEntity> members;
    private volatile boolean edited;
    private volatile Negative negative;

    private JobSiteNeighbors(ArrayList<LivingEntity> members) {
        this.members = members;
    }

    public static List<LivingEntity> copySorted(Object[] candidates, int size, LivingEntity observer) {
        var members = new ArrayList<LivingEntity>(size);
        for (int i = 0; i < size; i++) members.add((LivingEntity) candidates[i]);
        return observer instanceof Villager && size != 0 ? new JobSiteNeighbors(members) : members;
    }

    public static void siteGiven() {
        JOB_SITES.incrementAndGet();
    }

    public boolean noRivalAt(GlobalPos site) {
        if (edited) return false;
        long generation = JOB_SITES.get();
        Negative previous = negative;
        if (previous != null && previous.generation == generation && site.equals(previous.site)) return true;
        for (int i = 0, n = members.size(); i < n; i++) {
            if (!(members.get(i) instanceof Villager villager)) continue;
            // Do not exempt a particular villager: another brain may use this same list.
            if (villager.getClass() != Villager.class) return false;
            var memory = villager.getBrain().getMemoryInternal(MemoryModuleType.JOB_SITE);
            if (memory == null || memory.isPresent() && site.equals(memory.get())) return false;
        }
        if (edited || JOB_SITES.get() != generation) return false;
        negative = new Negative(site, generation);
        return true;
    }

    @Override public LivingEntity get(int index) { return members.get(index); }
    @Override public int size() { return members.size(); }

    // AbstractList's iterators and views write through these methods, never to the private backing list.
    @Override
    public LivingEntity set(int index, LivingEntity entity) {
        edited = true;
        return members.set(index, entity);
    }

    @Override
    public void add(int index, LivingEntity entity) {
        edited = true;
        members.add(index, entity);
        modCount++;
    }

    @Override
    public boolean addAll(int index, Collection<? extends LivingEntity> entities) {
        edited = true;
        if (!members.addAll(index, entities)) return false;
        modCount++;
        return true;
    }

    @Override
    public LivingEntity remove(int index) {
        edited = true;
        LivingEntity entity = members.remove(index);
        modCount++;
        return entity;
    }

    @Override
    protected void removeRange(int fromIndex, int toIndex) {
        edited = true;
        members.subList(fromIndex, toIndex).clear();
        modCount++;
    }
}
