package top.srcrs.workbuddy;

/**
 * 日志输出口子。
 *
 * <p>上游脚本靠一个闭包 {@code log(msg)} 把「时间戳 + 账号标签」拼进每一行；
 * 这里抽成接口，主流程负责带上账号前缀，各子模块只管给正文。</p>
 *
 * @author srcrs
 */
public interface WbLog {

    void log(String message);

    /**
     * 给日志加上固定前缀（账号标签），便于并发/多账号时区分来源
     */
    static WbLog prefixed(WbLog delegate, String prefix) {
        return message -> delegate.log(prefix + message);
    }

    static WbLog noop() {
        return message -> {
        };
    }
}
