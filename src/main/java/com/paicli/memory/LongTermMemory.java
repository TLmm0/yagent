package com.paicli.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 长期记忆 - 跨对话持久化的关键信息
 *
 * 职责：
 * 1. 持久化用户偏好、项目事实、关键决策等，每条带创建时间和最后更新时间
 * 2. 支持关键词检索
 * 3. 在相同类型和作用域内，基于规范化内容近似匹配自动去重
 * 4. 冲突更新：新说法取代旧说法时原地改写，旧内容留在修订历史里
 * 5. 每次改动立即落盘
 *
 * <p>同一个文件会被好几个 PaiCLI 进程同时用（同时开几个会话很常见）。所以每次改动都在文件锁里
 * 先重读磁盘、在最新内容上改、写临时文件再原子替换；读之前发现文件被别的进程换过也重新加载。
 * 以前每个进程只在启动时读一次，写的时候拿自己内存里那份整个覆盖：会话 A 刚把「Java 17」更新成「Java 21」，
 * 早就开着的会话 B 随手存一条别的，就把「Java 17」写了回去，A 的更新和 A 新存的条目一起丢掉。</p>
 */
public class LongTermMemory implements Memory {
    private static final Logger log = LoggerFactory.getLogger(LongTermMemory.class);
    private static final String STORAGE_DIR_PROPERTY = "paicli.memory.dir";
    private static final String STORAGE_DIR_ENV = "PAICLI_MEMORY_DIR";
    private static final String STORAGE_FILE = "long_term_memory.json";
    private static final String LOCK_FILE = STORAGE_FILE + ".lock";
    /** 等别的进程释放文件锁的上限；超时就不带锁写，宁可冒一次覆盖的险也不让记忆写不进去。 */
    private static final long LOCK_WAIT_MILLIS = 2000;
    /**
     * 同一个 JVM 里对同一个文件的改动先在这里排队。FileLock 只管进程之间，
     * 同一 JVM 里对同一文件第二次加锁不会等待，而是直接抛 OverlappingFileLockException。
     */
    private static final Map<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Map<String, MemoryEntry> entries;
    private final ObjectMapper mapper;
    private final File storageFile;
    private final Path lockPath;
    private final Object jvmLock;
    private int tokenCount;
    /** 内存里这份对应的磁盘文件指纹；和磁盘上的对不上，说明别的进程改过。 */
    private DiskStamp loadedStamp = DiskStamp.ABSENT;

    /**
     * 新记忆和已有条目内容相近（可能是同一件事的旧说法）时怎么办。
     */
    public enum SimilarPolicy {
        /** 不找相近条目，只去重。 */
        IGNORE,
        /** 照常写入，相近条目放进结果里提示。 */
        REPORT,
        /** 有相近条目就不写入，交给调用方先判断是更新还是新事实。 */
        HOLD
    }

    /**
     * 写入一条新记忆的结果。
     *
     * @param entry   库里对应的那条：新写入的，或已有的重复条目；HELD 时为 null
     * @param similar 同一存储位置里内容相近、可能在说同一件事的已有条目
     */
    public record StoreResult(Outcome outcome, MemoryEntry entry, List<MemoryEntry> similar) {
        public enum Outcome { STORED, DUPLICATE, HELD }
    }

    /** 冲突更新时由旧条目算出的新内容、类型和元数据。 */
    public record Draft(String content, MemoryEntry.MemoryType type, Map<String, String> metadata) {
    }

    /**
     * 冲突更新的结果。
     *
     * @param updated  更新后的条目；要更新的 id 一个都找不到时为 null，此时什么都没改
     * @param previous 更新前的那一版
     * @param merged   并进来、已经删掉的其他条目
     * @param missing  不存在或当前项目看不到、因此没动的 id
     */
    public record ReplaceResult(MemoryEntry updated, MemoryEntry previous,
                                List<MemoryEntry> merged, List<String> missing) {
        public boolean applied() {
            return updated != null;
        }
    }

    public LongTermMemory() {
        this(resolveStorageDir());
    }

    public LongTermMemory(File storageDir) {
        this.entries = new LinkedHashMap<>();
        this.mapper = new ObjectMapper();
        this.mapper.enable(SerializationFeature.INDENT_OUTPUT);

        // 确保存储目录存在
        File dir = storageDir;
        if (!dir.exists()) {
            dir.mkdirs();
        }
        this.storageFile = new File(dir, STORAGE_FILE);
        this.lockPath = new File(dir, LOCK_FILE).toPath().toAbsolutePath().normalize();
        this.jvmLock = JVM_LOCKS.computeIfAbsent(lockPath, key -> new Object());

        // 启动时加载已有记忆
        synchronized (this) {
            refreshIfChanged();
        }
    }

    @Override
    public synchronized MemoryEntry store(MemoryEntry entry) {
        return store(entry, SimilarPolicy.IGNORE).entry();
    }

    /**
     * 写入一条新记忆。
     *
     * <p>type + scope + project 共同限定去重域，避免不同项目或不同可见性的记忆互相误杀：
     * 完全重复（含排版差异）的不再写入，返回已有那条。内容相近但不重复的已有条目按 {@code policy} 处理，
     * 判断它们是不是同一件事的事交给调用方——这里从不自动删改。</p>
     */
    public synchronized StoreResult store(MemoryEntry entry, SimilarPolicy policy) {
        return mutate(() -> {
            MemoryEntry duplicate = entries.values().stream()
                    .filter(existing -> MemoryDeduplicator.isDuplicate(existing, entry))
                    .findFirst()
                    .orElse(null);
            if (duplicate != null) {
                return Change.none(new StoreResult(StoreResult.Outcome.DUPLICATE, duplicate, List.of()));
            }
            List<MemoryEntry> similar = policy == SimilarPolicy.IGNORE
                    ? List.of()
                    : MemoryConflictDetector.candidates(entry, entries.values());
            if (policy == SimilarPolicy.HOLD && !similar.isEmpty()) {
                return Change.none(new StoreResult(StoreResult.Outcome.HELD, null, similar));
            }
            put(entry);
            return Change.of(new StoreResult(StoreResult.Outcome.STORED, entry, similar));
        });
    }

    /**
     * 冲突更新：新说法取代 {@code ids} 列出的已有记忆。
     *
     * <p>第一条找得到的原地改写：id 和创建时间不变，更新时间记为现在，旧内容进修订历史。
     * 其余几条并进它之后删除，原文同样留档；同一去重域里和新内容重复的条目也并进来——
     * 用户先 /save 了新说法、看到冲突提示再 /save --replace 时，不该留下两份。</p>
     *
     * @param projectKey 只认这个项目下可见的条目，别的项目的记忆改不到
     * @param rewrite    由旧条目算出新内容（比如没指定类型时沿用旧的），在锁里调用，拿到的一定是最新那一版
     */
    public synchronized ReplaceResult replace(List<String> ids, String projectKey, Function<MemoryEntry, Draft> rewrite) {
        return mutate(() -> {
            List<MemoryEntry> found = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (String id : new LinkedHashSet<>(ids)) {
                MemoryEntry entry = entries.get(id);
                if (entry != null && isVisibleInProject(entry, projectKey)) {
                    found.add(entry);
                } else {
                    missing.add(id);
                }
            }
            if (found.isEmpty()) {
                return Change.none(new ReplaceResult(null, null, List.of(), List.copyOf(missing)));
            }

            MemoryEntry target = found.get(0);
            Draft draft = rewrite.apply(target);
            MemoryEntry probe = new MemoryEntry(target.getId(), draft.content(), draft.type(), draft.metadata(), 0);
            List<MemoryEntry> absorbed = new ArrayList<>(found.subList(1, found.size()));
            for (MemoryEntry other : entries.values()) {
                if (other != target && !absorbed.contains(other) && MemoryDeduplicator.isDuplicate(other, probe)) {
                    absorbed.add(other);
                }
            }

            MemoryEntry updated = target.revise(draft.content(), draft.type(), draft.metadata(), Instant.now(), absorbed);
            absorbed.forEach(other -> remove(other.getId()));
            put(updated);
            return Change.of(new ReplaceResult(updated, target, List.copyOf(absorbed), List.copyOf(missing)));
        });
    }

    @Override
    public synchronized Optional<MemoryEntry> retrieve(String id) {
        refreshIfChanged();
        return Optional.ofNullable(entries.get(id));
    }

    @Override
    public List<MemoryEntry> search(String query, int limit) {
        return search(query, limit, null);
    }

    /** 命中的条目按最后更新时间从新到旧，limit 截掉的是最旧的。 */
    public synchronized List<MemoryEntry> search(String query, int limit, String projectKey) {
        refreshIfChanged();
        Set<String> queryTokens = MemoryQueryTokenizer.tokenize(query);

        return entries.values().stream()
                .filter(entry -> isVisibleInProject(entry, projectKey))
                .filter(entry -> {
                    if (MemoryQueryTokenizer.matches(entry.getContent(), queryTokens)) {
                        return true;
                    }
                    return entry.getMetadata().values().stream()
                            .anyMatch(value -> MemoryQueryTokenizer.matches(value, queryTokens));
                })
                .sorted(Comparator.comparing(MemoryEntry::getUpdatedAt).reversed())
                .limit(limit)
                .collect(Collectors.toList());
    }

    @Override
    public synchronized List<MemoryEntry> getAll() {
        refreshIfChanged();
        return new ArrayList<>(entries.values());
    }

    public synchronized List<MemoryEntry> getAll(String projectKey) {
        refreshIfChanged();
        return entries.values().stream()
                .filter(entry -> isVisibleInProject(entry, projectKey))
                .collect(Collectors.toList());
    }

    @Override
    public synchronized boolean delete(String id) {
        return mutate(() -> remove(id) != null ? Change.of(true) : Change.none(false));
    }

    @Override
    public synchronized void clear() {
        mutate(() -> {
            entries.clear();
            tokenCount = 0;
            return Change.of(Boolean.TRUE);
        });
    }

    @Override
    public synchronized int getTokenCount() {
        refreshIfChanged();
        return tokenCount;
    }

    @Override
    public synchronized int size() {
        refreshIfChanged();
        return entries.size();
    }

    /**
     * 按类型筛选记忆
     */
    public synchronized List<MemoryEntry> getByType(MemoryEntry.MemoryType type) {
        refreshIfChanged();
        return entries.values().stream()
                .filter(entry -> entry.getType() == type)
                .collect(Collectors.toList());
    }

    public static boolean isVisibleInProject(MemoryEntry entry, String projectKey) {
        String scope = scopeOf(entry);
        if ("global".equals(scope)) {
            return true;
        }
        String entryProject = entry.getMetadata().get("project");
        return projectKey != null && !projectKey.isBlank() && Objects.equals(entryProject, projectKey);
    }

    public static String scopeOf(MemoryEntry entry) {
        String scope = entry.getMetadata().get("scope");
        if ("project".equalsIgnoreCase(scope)) {
            return "project";
        }
        return "global";
    }

    private void put(MemoryEntry entry) {
        MemoryEntry previous = entries.put(entry.getId(), entry);
        if (previous != null) {
            tokenCount -= previous.getTokenCount();
        }
        tokenCount += entry.getTokenCount();
    }

    private MemoryEntry remove(String id) {
        MemoryEntry removed = entries.remove(id);
        if (removed != null) {
            tokenCount -= removed.getTokenCount();
        }
        return removed;
    }

    private void replaceEntries(List<MemoryEntry> loaded) {
        entries.clear();
        tokenCount = 0;
        loaded.forEach(this::put);
    }

    /**
     * 一次改动：拿锁 → 重读磁盘 → 在最新内容上改 → 有变化才写回。调用方须已持有 {@code this} 的锁。
     */
    private <T> T mutate(Supplier<Change<T>> change) {
        synchronized (jvmLock) {
            try (ProcessLock ignored = acquireProcessLock()) {
                refreshBeforeWrite();
                Change<T> result = change.get();
                if (result.changed()) {
                    saveToDisk();
                }
                return result.value();
            }
        }
    }

    /** 读之前：磁盘上的文件被别的进程换过就重新加载；读不出来就沿用内存里这份，下次再试。 */
    private void refreshIfChanged() {
        DiskStamp current = DiskStamp.of(storageFile.toPath());
        if (current.equals(loadedStamp)) {
            return;
        }
        if (current.equals(DiskStamp.ABSENT)) {
            // 文件被删掉了：照着清空，用户手动删文件就是想把记忆清掉
            replaceEntries(List.of());
            loadedStamp = current;
            return;
        }
        try {
            replaceEntries(readFromDisk());
            loadedStamp = current;
            log.info("加载了 {} 条长期记忆", entries.size());
        } catch (IOException e) {
            log.warn("加载长期记忆失败，沿用内存里的版本: {}", e.getMessage());
        }
    }

    /**
     * 写之前：和 {@link #refreshIfChanged()} 一样重读，但文件读不出来时先备份一份——
     * 接下来的写入会覆盖它，以前这一步会把损坏但也许还救得回来的文件直接冲掉。
     */
    private void refreshBeforeWrite() {
        refreshIfChanged();
        DiskStamp current = DiskStamp.of(storageFile.toPath());
        if (current.equals(loadedStamp) || current.equals(DiskStamp.ABSENT)) {
            return;
        }
        Path backup = storageFile.toPath().resolveSibling(STORAGE_FILE + ".unreadable-" + System.currentTimeMillis());
        try {
            Files.copy(storageFile.toPath(), backup, StandardCopyOption.REPLACE_EXISTING);
            log.warn("长期记忆文件读不出来，已备份到 {}，这次写入会在内存里的版本上进行", backup);
        } catch (IOException e) {
            log.warn("长期记忆文件读不出来，备份也失败: {}", e.getMessage());
        }
        loadedStamp = current;
    }

    /**
     * 持久化到磁盘：先写同目录临时文件再原子替换，别的进程任何时候读到的都是完整的一份。
     */
    private void saveToDisk() {
        Path target = storageFile.toPath();
        Path temp = null;
        try {
            if (Files.isSymbolicLink(target)) {
                // 链接到别处（比如 dotfiles 仓库）的记忆文件写到真实位置，别把链接换成普通文件
                target = target.toRealPath();
            }
            temp = Files.createTempFile(target.getParent(), STORAGE_FILE + ".", ".tmp");
            List<Map<String, Object>> dataList = entries.values().stream()
                    .map(this::entryToMap)
                    .collect(Collectors.toList());
            mapper.writeValue(temp.toFile(), dataList);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            loadedStamp = DiskStamp.of(storageFile.toPath());
        } catch (IOException e) {
            log.warn("长期记忆持久化失败: {}", e.getMessage(), e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件删不掉不影响记忆本身
                }
            }
        }
    }

    private static File resolveStorageDir() {
        String configuredDir = System.getProperty(STORAGE_DIR_PROPERTY);
        if (configuredDir == null || configuredDir.isBlank()) {
            configuredDir = System.getenv(STORAGE_DIR_ENV);
        }
        if (configuredDir != null && !configuredDir.isBlank()) {
            return new File(configuredDir);
        }
        return new File(new File(System.getProperty("user.home"), ".paicli"), "memory");
    }

    /**
     * 从磁盘加载；单个条目解析失败只跳过那一条，整个文件不是合法 JSON 才抛异常。
     */
    @SuppressWarnings("unchecked")
    private List<MemoryEntry> readFromDisk() throws IOException {
        if (Files.size(storageFile.toPath()) == 0) {
            return List.of();
        }
        List<Map<String, Object>> dataList = mapper.readValue(storageFile, List.class);
        List<MemoryEntry> loaded = new ArrayList<>();
        for (Map<String, Object> data : dataList) {
            MemoryEntry entry = mapToEntry(data);
            if (entry != null) {
                loaded.add(entry);
            }
        }
        return loaded;
    }

    private Map<String, Object> entryToMap(MemoryEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entry.getId());
        map.put("content", entry.getContent());
        map.put("type", entry.getType().name());
        map.put("timestamp", entry.getTimestamp().toString());
        map.put("updatedAt", entry.getUpdatedAt().toString());
        map.put("metadata", entry.getMetadata());
        map.put("tokenCount", entry.getTokenCount());
        if (!entry.getRevisions().isEmpty()) {
            List<Map<String, Object>> revisions = new ArrayList<>();
            for (MemoryEntry.Revision revision : entry.getRevisions()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("content", revision.content());
                item.put("recordedAt", revision.recordedAt().toString());
                revisions.add(item);
            }
            map.put("revisions", revisions);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private MemoryEntry mapToEntry(Map<String, Object> map) {
        try {
            String id = (String) map.get("id");
            String content = (String) map.get("content");
            if (id == null || content == null) {
                return null;
            }
            // 容错解析：老数据里的 FACT / CONVERSATION 等归到 PROJECT，不能让它们无声消失
            MemoryEntry.MemoryType type = MemoryEntry.MemoryType.parseOrDefault((String) map.get("type"));
            Instant timestamp = parseInstant(map.get("timestamp"));
            // 老数据没有 updatedAt 和 revisions：按「没改过」处理
            Instant updatedAt = parseInstant(map.get("updatedAt"));
            Map<String, String> metadata = new HashMap<>();
            Object metaObj = map.get("metadata");
            if (metaObj instanceof Map) {
                ((Map<String, Object>) metaObj).forEach((k, v) -> metadata.put(k, String.valueOf(v)));
            }
            int tokenCount = map.get("tokenCount") instanceof Number n ? n.intValue() : MemoryEntry.estimateTokens(content);
            List<MemoryEntry.Revision> revisions = new ArrayList<>();
            if (map.get("revisions") instanceof List<?> items) {
                for (Object item : items) {
                    if (item instanceof Map<?, ?> revision && revision.get("content") instanceof String text) {
                        Instant recordedAt = parseInstant(revision.get("recordedAt"));
                        if (recordedAt != null) {
                            revisions.add(new MemoryEntry.Revision(text, recordedAt));
                        }
                    }
                }
            }
            return new MemoryEntry(id, content, type, timestamp, updatedAt, metadata, tokenCount, revisions);
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant parseInstant(Object value) {
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Instant.parse(text);
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * 生成记忆状态摘要
     */
    public synchronized String getStatusSummary() {
        refreshIfChanged();
        Map<MemoryEntry.MemoryType, Long> typeCounts = entries.values().stream()
                .collect(Collectors.groupingBy(MemoryEntry::getType, Collectors.counting()));
        long updated = entries.values().stream().filter(MemoryEntry::wasUpdated).count();

        return String.format("长期记忆: %d条 / %d tokens (user: %d, feedback: %d, project: %d, reference: %d；更新过 %d 条)",
                entries.size(), tokenCount,
                typeCounts.getOrDefault(MemoryEntry.MemoryType.USER, 0L),
                typeCounts.getOrDefault(MemoryEntry.MemoryType.FEEDBACK, 0L),
                typeCounts.getOrDefault(MemoryEntry.MemoryType.PROJECT, 0L),
                typeCounts.getOrDefault(MemoryEntry.MemoryType.REFERENCE, 0L),
                updated);
    }

    /**
     * 进程间的文件锁；拿不到（只读目录、文件系统不支持、别的进程一直不放）时退回不带锁写。
     */
    private ProcessLock acquireProcessLock() {
        FileChannel channel = null;
        try {
            Files.createDirectories(lockPath.getParent());
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            long deadline = System.currentTimeMillis() + LOCK_WAIT_MILLIS;
            while (true) {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    FileChannel held = channel;
                    return () -> {
                        try {
                            lock.release();
                            held.close();
                        } catch (IOException ignored) {
                            // 进程退出时操作系统也会释放
                        }
                    };
                }
                if (System.currentTimeMillis() >= deadline) {
                    log.warn("等长期记忆文件锁超时（{}ms），这次不带锁写入", LOCK_WAIT_MILLIS);
                    break;
                }
                Thread.sleep(20);
            }
        } catch (IOException | OverlappingFileLockException e) {
            log.warn("长期记忆文件锁不可用，这次不带锁写入: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // 没拿到锁的通道，关不掉也无所谓
            }
        }
        return () -> { };
    }

    private interface ProcessLock extends AutoCloseable {
        @Override
        void close();
    }

    private record Change<T>(T value, boolean changed) {
        static <T> Change<T> of(T value) {
            return new Change<>(value, true);
        }

        static <T> Change<T> none(T value) {
            return new Change<>(value, false);
        }
    }

    /**
     * 文件指纹：inode + 修改时间 + 大小。原子替换每次都换一个新 inode，
     * 老版本进程原地覆盖也会改修改时间，两种写法都认得出来。
     */
    private record DiskStamp(Object fileKey, FileTime modified, long size) {
        static final DiskStamp ABSENT = new DiskStamp(null, null, -1);

        static DiskStamp of(Path file) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                return new DiskStamp(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
            } catch (IOException e) {
                return ABSENT;
            }
        }
    }
}
