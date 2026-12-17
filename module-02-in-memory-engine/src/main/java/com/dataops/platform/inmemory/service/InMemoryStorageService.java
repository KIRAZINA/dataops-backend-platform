package com.dataops.platform.inmemory.service;

import com.dataops.platform.common.event.DataRecordIngestedEvent;
import com.dataops.platform.common.model.DataRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * In-memory storage service for managing data records.
 * Uses built-in concurrent collections to provide thread-safe cache semantics.
 *
 * <p>Note: methods here are intentionally NOT annotated {@code @Transactional}.
 * This class holds no transactional resources; the annotation would be misleading.
 *
 * <p>Records are added only via {@link #saveRecord(DataRecord)} / {@link #saveRecords(List)},
 * which take fully-built {@link DataRecord} instances (typically produced upstream by
 * {@code IngestionService} once JPA has assigned the ID). This service does not generate keys.
 *
 * <h3>Bounded capacity</h3>
 * The store is a bounded FIFO cache: at most {@code app.inmemory.max-records}
 * records (default 10 000) are retained. When a save pushes the size above the
 * limit, the oldest inserted records are evicted from the master list and from
 * every index ({@code idIndex}, {@code sourceIndex}, {@code typeIndex}). This
 * prevents unbounded heap growth in long-running processes while keeping the
 * hottest (most recently ingested) records available.
 *
 * <p>All mutations (save, remove, clear) are serialized under a write lock and
 * reads take the read lock, so a concurrent reader never observes a record in
 * the master list but missing from an index (or vice versa).
 *
 * <h3>Cache invalidation</h3>
 * Both write methods evict the {@code analytics-stats} and {@code analytics-sorted}
 * caches declared in the monolith's {@code CacheConfig}. Analytics now reads from
 * the database (see {@code PersistenceService}), which performs the authoritative
 * eviction on database writes; the eviction here remains as defence in depth for
 * deployments that still mirror writes into this store.
 */
@Slf4j
@Service
public class InMemoryStorageService {

    /** Default capacity when the property is absent or not a positive number. */
    public static final int DEFAULT_MAX_RECORDS = 10_000;

    private final CopyOnWriteArrayList<DataRecord> records = new CopyOnWriteArrayList<>();
    private final ConcurrentMap<String, CopyOnWriteArrayList<DataRecord>> sourceIndex = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CopyOnWriteArrayList<DataRecord>> typeIndex = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DataRecord> idIndex = new ConcurrentHashMap<>();

    /**
     * Insertion-ordered set of record ids. A {@link LinkedHashSet} gives O(1)
     * membership/removal while preserving the FIFO order needed for eviction.
     * Guarded by {@link #lock}'s write lock.
     */
    private final LinkedHashSet<String> insertionOrder = new LinkedHashSet<>();

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Lock readLock = lock.readLock();
    private final Lock writeLock = lock.writeLock();

    private final ApplicationEventPublisher eventPublisher;

    /**
     * Maximum number of records retained. Field-initialized so manually
     * constructed instances (unit tests, standalone contexts) behave exactly
     * like Spring-managed ones before {@code @Value} injection.
     */
    @Value("${app.inmemory.max-records:10000}")
    private int maxRecords = DEFAULT_MAX_RECORDS;

    @Autowired
    public InMemoryStorageService(ApplicationEventPublisher eventPublisher) {
        this(eventPublisher, DEFAULT_MAX_RECORDS);
    }

    public InMemoryStorageService(ApplicationEventPublisher eventPublisher, int maxRecords) {
        this.eventPublisher = eventPublisher;
        this.maxRecords = maxRecords > 0 ? maxRecords : DEFAULT_MAX_RECORDS;
    }

    @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    public DataRecord saveRecord(DataRecord record) {
        writeLock.lock();
        try {
            addRecordLocked(record);
        } finally {
            writeLock.unlock();
        }
        return record;
    }

    @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    public List<DataRecord> saveRecords(List<DataRecord> recordsToSave) {
        writeLock.lock();
        try {
            for (DataRecord record : recordsToSave) {
                addRecordLocked(record);
            }
        } finally {
            writeLock.unlock();
        }
        return recordsToSave;
    }

    public DataRecord findById(String id) {
        log.debug("Searching for record with ID: {}", id);
        DataRecord record = idIndex.get(id);
        if (record != null) {
            log.debug("Found record with ID: {}", id);
        } else {
            log.warn("Record with ID: {} not found", id);
        }
        return record;
    }

    public List<DataRecord> findBySource(String source) {
        log.debug("Finding records by source: {}", source);
        readLock.lock();
        try {
            List<DataRecord> result = sourceIndex.getOrDefault(source, new CopyOnWriteArrayList<>());
            log.debug("Found {} records by source: {}", result.size(), source);
            return List.copyOf(result);
        } finally {
            readLock.unlock();
        }
    }

    public List<DataRecord> findByType(String type) {
        log.debug("Finding records by type: {}", type);
        readLock.lock();
        try {
            List<DataRecord> result = typeIndex.getOrDefault(type, new CopyOnWriteArrayList<>());
            log.debug("Found {} records by type: {}", result.size(), type);
            return List.copyOf(result);
        } finally {
            readLock.unlock();
        }
    }

    public List<DataRecord> findAllRecords() {
        log.debug("Retrieving all records, current count: {}", records.size());
        readLock.lock();
        try {
            return List.copyOf(records);
        } finally {
            readLock.unlock();
        }
    }

    public List<DataRecord> findAllRecordsPaginated(int page, int pageSize) {
        log.debug("Retrieving records with pagination: page={}, pageSize={}", page, pageSize);
        validatePagination(page, pageSize);

        readLock.lock();
        try {
            List<DataRecord> snapshot = List.copyOf(records);
            int start = page * pageSize;
            int end = Math.min(start + pageSize, snapshot.size());

            if (start >= snapshot.size()) {
                log.debug("Requested page {} is beyond available records", page);
                return Collections.emptyList();
            }

            List<DataRecord> result = new ArrayList<>(snapshot.subList(start, end));
            log.debug("Retrieved {} records for page {}", result.size(), page);
            return Collections.unmodifiableList(result);
        } finally {
            readLock.unlock();
        }
    }

    public List<DataRecord> findBySourcePaginated(String source, int page, int pageSize) {
        log.debug("Finding paginated records by source: {}, page={}, pageSize={}", source, page, pageSize);
        validatePagination(page, pageSize);

        readLock.lock();
        try {
            List<DataRecord> snapshot = List.copyOf(sourceIndex.getOrDefault(source, new CopyOnWriteArrayList<>()));
            int start = page * pageSize;
            int end = Math.min(start + pageSize, snapshot.size());

            if (start >= snapshot.size()) {
                log.debug("Requested page {} is beyond available records for source: {}", page, source);
                return Collections.emptyList();
            }

            List<DataRecord> result = new ArrayList<>(snapshot.subList(start, end));
            log.debug("Retrieved {} records for page {} by source: {}", result.size(), page, source);
            return Collections.unmodifiableList(result);
        } finally {
            readLock.unlock();
        }
    }

    public long getTotalRecordCount() {
        readLock.lock();
        try {
            return records.size();
        } finally {
            readLock.unlock();
        }
    }

    public long getTotalRecordCountBySource(String source) {
        readLock.lock();
        try {
            return sourceIndex.getOrDefault(source, new CopyOnWriteArrayList<>()).size();
        } finally {
            readLock.unlock();
        }
    }

    public void removeById(String id) {
        removeByKey(id);
    }

    /**
     * Removes the record indexed under {@code key}. In practice the record key
     * and id are the same value (both are the database id stringified), so this
     * is the deletion entry point used by the record lifecycle service.
     *
     * @return {@code true} when a record was present and removed
     */
    public boolean removeByKey(String key) {
        log.debug("Removing record with key: {}", key);
        if (key == null) {
            return false;
        }
        writeLock.lock();
        try {
            DataRecord record = idIndex.remove(key);
            if (record == null) {
                log.warn("Attempted to remove non-existent record with key: {}", key);
                return false;
            }

            records.remove(record);
            removeFromIndex(sourceIndex, record.getSource(), record);
            removeFromIndex(typeIndex, record.getType(), record);
            insertionOrder.remove(key);

            log.info("Removed record with key: {}", key);
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    public void clear() {
        log.info("Clearing all records from storage");
        writeLock.lock();
        try {
            records.clear();
            sourceIndex.clear();
            typeIndex.clear();
            idIndex.clear();
            insertionOrder.clear();
        } finally {
            writeLock.unlock();
        }
        log.info("Cleared all records from storage");
    }

    public int size() {
        readLock.lock();
        try {
            return records.size();
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Effective capacity: a non-positive configured value falls back to the
     * default so a misconfiguration cannot silently disable the bound.
     */
    private int capacity() {
        return maxRecords > 0 ? maxRecords : DEFAULT_MAX_RECORDS;
    }

    private void validatePagination(int page, int pageSize) {
        if (page < 0) {
            throw new IllegalArgumentException("Page number must be non-negative");
        }
        if (pageSize < 1 || pageSize > 500) {
            throw new IllegalArgumentException("Page size must be between 1 and 500");
        }
    }

    /**
     * Must be called while holding the write lock.
     */
    private void addRecordLocked(DataRecord record) {
        String id = record.id();

        // Re-saving an existing id replaces the previous entry rather than
        // leaving a stale duplicate behind in the master list and indexes.
        DataRecord previous = idIndex.remove(id);
        if (previous != null) {
            records.remove(previous);
            removeFromIndex(sourceIndex, previous.getSource(), previous);
            removeFromIndex(typeIndex, previous.getType(), previous);
            insertionOrder.remove(id);
        }

        records.add(record);
        idIndex.put(id, record);
        sourceIndex.computeIfAbsent(record.getSource(), key -> new CopyOnWriteArrayList<>()).add(record);
        typeIndex.computeIfAbsent(record.getType(), key -> new CopyOnWriteArrayList<>()).add(record);
        insertionOrder.add(id);

        evictOverflowLocked();

        eventPublisher.publishEvent(new DataRecordIngestedEvent(this, record));
        log.info("Saved record with ID: {} and key: {}", record.id(), record.getKey());
    }

    /**
     * Evicts oldest-inserted records until the store is within capacity.
     * Must be called while holding the write lock.
     */
    private void evictOverflowLocked() {
        int capacity = capacity();
        while (records.size() > capacity) {
            Iterator<String> oldest = insertionOrder.iterator();
            if (!oldest.hasNext()) {
                // Defensive: indexes out of sync would otherwise spin forever.
                log.warn("Insertion order empty while {} records remain; stopping eviction",
                        records.size());
                return;
            }

            String evictedId = oldest.next();
            oldest.remove();
            DataRecord evicted = idIndex.remove(evictedId);
            if (evicted == null) {
                continue;
            }

            records.remove(evicted);
            removeFromIndex(sourceIndex, evicted.getSource(), evicted);
            removeFromIndex(typeIndex, evicted.getType(), evicted);
            log.debug("Evicted oldest in-memory record id={} (capacity={})", evictedId, capacity);
        }
    }

    private static void removeFromIndex(
            ConcurrentMap<String, CopyOnWriteArrayList<DataRecord>> index,
            String key,
            DataRecord record) {
        index.computeIfPresent(key, (ignored, list) -> {
            list.remove(record);
            return list.isEmpty() ? null : list;
        });
    }
}
