import java.util.Locale;

/** 环境变量名和配置键之间的换算：SERVER_PORT ↔ server.port。 */
public final class EnvNames {

    private EnvNames() {
    }

    /** APP_ 前缀之外的环境变量一律不认，免得把 PATH、HOME 之类的读成配置。 */
    public static final String PREFIX = "APP_";

    public static String toPropertyKey(String envName) {
        if (envName == null || !envName.startsWith(PREFIX)) {
            return null;
        }
        String rest = envName.substring(PREFIX.length());
        if (rest.isEmpty()) {
            return null;
        }
        return rest.toLowerCase(Locale.ROOT).replace('_', '.');
    }
}
