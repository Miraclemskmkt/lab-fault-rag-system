package com.gzu.labfault.infra;

/**
 * 集成测试里断言异常原因的公共工具。
 *
 * <p>Spring 的异常翻译会把底层数据库/中间件的具体原因包在多层 cause 里，
 * 顶层消息往往只有 "bad SQL grammar" 之类的通用描述，判断原因必须取最内层。</p>
 */
final class Throwables {

    private Throwables() {
    }

    static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null ? "" : current.getMessage();
    }

    /** 整条 cause 链的消息拼接，便于定位只在中间层出现的错误码。 */
    static String fullMessage(Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        Throwable current = throwable;
        while (current != null) {
            if (current.getMessage() != null) {
                sb.append(current.getMessage()).append(" | ");
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return sb.toString();
    }
}
