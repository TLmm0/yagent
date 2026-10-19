/** 当前时间，单位毫秒。抽成接口是为了测试里能手动拨表。 */
public interface Clock {
    long millis();
}
