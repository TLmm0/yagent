import java.time.ZoneId;

/** 站点设置。所有「按天」的统计都按这里配置的时区切日。 */
public record Settings(ZoneId zone) {

    public static Settings shanghai() {
        return new Settings(ZoneId.of("Asia/Shanghai"));
    }
}
