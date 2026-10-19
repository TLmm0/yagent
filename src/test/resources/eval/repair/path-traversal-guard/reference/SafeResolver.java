import java.nio.file.Path;

/**
 * 把用户传来的相对路径解析到数据根目录下。
 * <p>解析结果必须落在根目录之内（等于根目录本身也算在内）；否则抛 {@link SecurityException}。
 * 用户传绝对路径也一样要检查，不能因为是绝对路径就放行。</p>
 */
public final class SafeResolver {

    private final Path root;

    public SafeResolver(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path resolve(String userPath) {
        // 先 normalize 消掉 ..，再按路径段比较：字符串前缀会把 /srv/app/data-backup 当成 /srv/app/data 里面
        Path candidate = root.resolve(userPath).normalize();
        if (!candidate.startsWith(root)) {
            throw new SecurityException("path escapes data root: " + userPath);
        }
        return candidate;
    }

    public Path root() {
        return root;
    }
}
