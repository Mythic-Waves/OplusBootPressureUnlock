package com.fixstartup.oplusbp.resolve;

/** 解析层用的日志出口：不依赖 android.util.Log，方便在桌面 JVM 上跑测试。 */
public interface LogSink {

    void info(String message);

    void warn(String message, Throwable error);
}
