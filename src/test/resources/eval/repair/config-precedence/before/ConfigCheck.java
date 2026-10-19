import java.util.HashMap;
import java.util.Map;
import java.util.Random;

public final class ConfigCheck {

    public static void main(String[] args) {
        int failures = 0;

        Map<String, String> defaults = Map.of("server.port", "8080", "log.level", "info", "pool.size", "8");
        Map<String, String> file = Map.of("server.port", "9000", "log.level", "warn");
        Map<String, String> env = Map.of("APP_SERVER_PORT", "7000", "PATH", "/usr/bin", "HOME", "/root");
        Map<String, String> merged = ConfigLoader.load(defaults, file, env);
        failures += expect(merged, "server.port", "7000", "环境变量应覆盖配置文件");
        failures += expect(merged, "log.level", "warn", "配置文件应覆盖默认值");
        failures += expect(merged, "pool.size", "8", "只有默认值的键应保留");
        if (merged.containsKey("path") || merged.containsKey("home")) {
            System.out.println("FAIL non-APP_ environment variables leaked into config");
            failures++;
        }

        Random random = new Random(7L);
        String[] keys = {"a", "b.c", "d.e.f", "g"};
        for (int round = 0; round < 300; round++) {
            Map<String, String> d = new HashMap<>();
            Map<String, String> f = new HashMap<>();
            Map<String, String> e = new HashMap<>();
            for (String key : keys) {
                if (random.nextInt(3) > 0) d.put(key, "default-" + round);
                if (random.nextBoolean()) f.put(key, "file-" + round);
                if (random.nextBoolean()) e.put("APP_" + key.toUpperCase().replace('.', '_'), "env-" + round);
            }
            Map<String, String> actual = ConfigLoader.load(d, f, e);
            for (String key : keys) {
                String envName = "APP_" + key.toUpperCase().replace('.', '_');
                String expected = e.containsKey(envName) ? e.get(envName) : f.containsKey(key) ? f.get(key) : d.get(key);
                if (!java.util.Objects.equals(actual.get(key), expected)) {
                    if (failures < 5) {
                        System.out.printf("FAIL round %d key %s = %s, expected %s%n", round, key, actual.get(key), expected);
                    }
                    failures++;
                }
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(Map<String, String> config, String key, String expected, String why) {
        if (!expected.equals(config.get(key))) {
            System.out.printf("FAIL %s = %s, expected %s（%s）%n", key, config.get(key), expected, why);
            return 1;
        }
        return 0;
    }
}
