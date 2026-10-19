import java.util.HashMap;
import java.util.Map;

/**
 * 三层配置合并。优先级从高到低：
 * <ol>
 *   <li>环境变量（只认 APP_ 前缀，APP_SERVER_PORT 对应 server.port）</li>
 *   <li>配置文件</li>
 *   <li>代码里的默认值</li>
 * </ol>
 * 高优先级的值覆盖低优先级的同名键；只在低层出现的键原样保留。
 */
public final class ConfigLoader {

    private ConfigLoader() {
    }

    public static Map<String, String> load(Map<String, String> defaults,
                                           Map<String, String> fileProperties,
                                           Map<String, String> environment) {
        Map<String, String> merged = new HashMap<>(defaults);
        // 低优先级先放、高优先级后放：后写入的覆盖先写入的
        merged.putAll(fileProperties);
        for (Map.Entry<String, String> env : environment.entrySet()) {
            String key = EnvNames.toPropertyKey(env.getKey());
            if (key != null) {
                merged.put(key, env.getValue());
            }
        }
        return merged;
    }
}
