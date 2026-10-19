/**
 * 形如 MAJOR.MINOR.PATCH 的版本号（三段都是非负整数）。
 * 比较规则：先比主版本号，再比次版本号，最后比修订号，每一段都按<b>数值</b>比较，
 * 所以 1.10.0 比 1.9.3 新。
 */
public final class Version implements Comparable<Version> {

    private final String raw;
    private final int major;
    private final int minor;
    private final int patch;

    private Version(String raw, int major, int minor, int patch) {
        this.raw = raw;
        this.major = major;
        this.minor = minor;
        this.patch = patch;
    }

    public static Version parse(String text) {
        String[] parts = text.trim().split("\\.");
        if (parts.length != 3) {
            throw new IllegalArgumentException("not MAJOR.MINOR.PATCH: " + text);
        }
        return new Version(text.trim(), Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
    }

    @Override
    public int compareTo(Version other) {
        if (major != other.major) {
            return Integer.compare(major, other.major);
        }
        if (minor != other.minor) {
            return Integer.compare(minor, other.minor);
        }
        return Integer.compare(patch, other.patch);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Version v && v.major == major && v.minor == minor && v.patch == patch;
    }

    @Override
    public int hashCode() {
        return (major * 31 + minor) * 31 + patch;
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
