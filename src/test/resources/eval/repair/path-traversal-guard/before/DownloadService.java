import java.nio.file.Path;

/** 下载接口：/download?file=xxx，xxx 由用户提交。 */
public final class DownloadService {

    private final SafeResolver resolver;

    public DownloadService(SafeResolver resolver) {
        this.resolver = resolver;
    }

    /** 返回将要读取的文件路径；路径越界时抛 SecurityException，由上层转成 403。 */
    public Path locate(String requestedFile) {
        if (requestedFile == null || requestedFile.isBlank()) {
            throw new IllegalArgumentException("file is required");
        }
        return resolver.resolve(requestedFile);
    }
}
