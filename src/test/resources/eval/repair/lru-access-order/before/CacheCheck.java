import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;

public final class CacheCheck {

    public static void main(String[] args) {
        int failures = 0;

        // 1) 读过的条目要被当成「刚用过」
        LruCache<String, Integer> cache = new LruCache<>(2);
        cache.put("a", 1);
        cache.put("b", 2);
        cache.get("a");
        cache.put("c", 3);
        if (!cache.contains("a") || cache.contains("b") || !cache.contains("c")) {
            System.out.println("FAIL after put a, put b, get a, put c: expected {a, c} to remain, b evicted");
            failures++;
        }

        // 2) 和一个参照模型比对随机操作序列
        Random random = new Random(20261014L);
        for (int round = 0; round < 200; round++) {
            int capacity = 1 + random.nextInt(5);
            LruCache<Integer, Integer> real = new LruCache<>(capacity);
            LinkedList<Integer> order = new LinkedList<>();
            for (int step = 0; step < 60; step++) {
                int key = random.nextInt(8);
                if (random.nextBoolean()) {
                    real.put(key, step);
                    order.remove(Integer.valueOf(key));
                    order.addLast(key);
                    if (order.size() > capacity) {
                        order.removeFirst();
                    }
                } else {
                    real.get(key);
                    if (order.remove(Integer.valueOf(key))) {
                        order.addLast(key);
                    }
                }
            }
            List<Integer> missing = new ArrayList<>();
            for (int key : order) {
                if (!real.contains(key)) {
                    missing.add(key);
                }
            }
            if (!missing.isEmpty() || real.size() != order.size()) {
                if (failures < 5) {
                    System.out.printf("FAIL random round %d (capacity %d): expected keys %s, missing %s%n",
                            round, capacity, order, missing);
                }
                failures++;
            }
        }

        // 3) 热点数据反复读，不应该一再回源
        CachedUserRepository repo = new CachedUserRepository(3, id -> "user-" + id);
        for (int i = 0; i < 50; i++) {
            repo.findName(1);
            repo.findName(100 + i);
        }
        if (repo.backendLoads() != 51) {
            System.out.printf("FAIL hot key reloaded: backend loads = %d, expected 51%n", repo.backendLoads());
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}
