import java.util.function.Function;

/** 在慢速的用户查询前面挡一层缓存。 */
public final class CachedUserRepository {

    private final LruCache<Integer, String> cache;
    private final Function<Integer, String> backend;
    private int backendLoads;

    public CachedUserRepository(int cacheSize, Function<Integer, String> backend) {
        this.cache = new LruCache<>(cacheSize);
        this.backend = backend;
    }

    public String findName(int userId) {
        String cached = cache.get(userId);
        if (cached != null) {
            return cached;
        }
        backendLoads++;
        String loaded = backend.apply(userId);
        cache.put(userId, loaded);
        return loaded;
    }

    public int backendLoads() {
        return backendLoads;
    }
}
