import java.util.List;

/** 从发布列表里挑最新版本，判断当前版本要不要升级。 */
public final class UpdateChecker {

    private UpdateChecker() {
    }

    public static Version latest(List<String> releases) {
        return releases.stream().map(Version::parse).max(Version::compareTo)
                .orElseThrow(() -> new IllegalArgumentException("no releases"));
    }

    public static boolean needsUpdate(String current, List<String> releases) {
        return Version.parse(current).compareTo(latest(releases)) < 0;
    }
}
