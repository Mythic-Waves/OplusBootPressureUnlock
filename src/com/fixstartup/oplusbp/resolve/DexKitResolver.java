package com.fixstartup.oplusbp.resolve;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.MethodData;

/**
 * 用 DexKit 在 {@code /system/framework} 的 jar 里按「方法名 → 类名 → 结构」三级匹配 hook 目标。
 *
 * <p>DexKit 的 native 库加载失败（例如 LSPosed 没把模块的 lib 路径注入 system_server）时，
 * 这里只打日志并返回 null，由内置的 {@link DexScanner} 兜底，不会影响模块其它逻辑。
 */
public final class DexKitResolver {

    private static final String BOOLEAN = "boolean";
    private static final String STRING = "java.lang.String";

    private static final int MIN_PARAMS = 5;
    private static final int MAX_PARAMS = 9;

    private static volatile Boolean nativeAvailable;

    private DexKitResolver() {
    }

    public static TargetSpec resolve(ClassLoader classLoader, LogSink log) {
        if (!ensureNative(log)) {
            return null;
        }
        for (File container : TargetResolver.candidateContainers()) {
            try (DexKitBridge bridge = DexKitBridge.create(container.getAbsolutePath())) {
                TargetSpec spec = fromBridge(bridge, container.getName(), log);
                if (spec != null) {
                    return spec;
                }
            } catch (Throwable t) {
                log.warn("dexkit: failed to search " + container, t);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- native

    private static boolean ensureNative(LogSink log) {
        Boolean available = nativeAvailable;
        if (available != null) {
            return available;
        }
        synchronized (DexKitResolver.class) {
            if (nativeAvailable != null) {
                return nativeAvailable;
            }
            try {
                System.loadLibrary("dexkit");
                nativeAvailable = Boolean.TRUE;
                log.info("dexkit: native library loaded");
            } catch (Throwable t) {
                nativeAvailable = Boolean.FALSE;
                log.warn("dexkit: libdexkit.so unavailable, fall back to built-in scanner", t);
            }
            return nativeAvailable;
        }
    }

    /** 供单测/诊断用：重置 native 探测结果。 */
    static void resetNativeStateForTest() {
        nativeAvailable = null;
    }

    // -------------------------------------------------------------- resolve

    private static TargetSpec fromBridge(DexKitBridge bridge, String source, LogSink log) {
        MethodData holder = findHolder(bridge, log);
        if (holder == null) {
            return null;
        }
        ConfigHit config = findConfig(bridge, log);
        if (config == null) {
            log.info("dexkit: " + source + " found " + holder.getDeclaredClassName()
                    + "#" + holder.getMethodName() + " but no auto-start list class");
            return null;
        }
        return new TargetSpec(holder.getDeclaredClassName(), holder.getMethodName(),
                config.className, config.filterName, "dexkit:" + source);
    }

    private static MethodData findHolder(DexKitBridge bridge, LogSink log) {
        // 1) 方法名还在
        List<MethodData> byName = bridge.findMethod(FindMethod.create().matcher(
                MethodMatcher.create()
                        .name(TargetResolver.LEGACY_HOLDER_METHOD)
                        .returnType(BOOLEAN)));
        MethodData best = pickBest(byName);
        if (best != null) {
            log.info("dexkit: method-name match -> " + best.getDeclaredClassName()
                    + "#" + best.getMethodName());
            return best;
        }

        // 2) 类名里还有 BootPressure
        List<ClassData> named = bridge.findClass(FindClass.create().matcher(
                ClassMatcher.create().className("BootPressure", StringMatchType.Contains, true)));
        for (ClassData clazz : named) {
            MethodData method = firstHookable(clazz.getMethods());
            if (method != null) {
                log.info("dexkit: BootPressure class match -> " + clazz.getName()
                        + "#" + method.getMethodName());
                return method;
            }
        }

        // 3) 结构匹配：同名重载 + boolean + 含 String 参数
        List<MethodData> shaped = bridge.findMethod(FindMethod.create().matcher(
                MethodMatcher.create()
                        .returnType(BOOLEAN)
                        .paramCount(MIN_PARAMS, MAX_PARAMS)
                        .addParamType(STRING)));
        Map<String, List<MethodData>> groups = new LinkedHashMap<>();
        for (MethodData method : shaped) {
            String key = method.getDeclaredClassName() + "#" + method.getMethodName();
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(method);
        }
        String bestKey = null;
        int bestScore = Integer.MIN_VALUE;
        for (Map.Entry<String, List<MethodData>> entry : groups.entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            String className = entry.getValue().get(0).getDeclaredClassName();
            int score = scoreClass(className) * 10 + entry.getValue().size();
            if (score > bestScore) {
                bestScore = score;
                bestKey = entry.getKey();
            }
        }
        if (bestKey != null) {
            MethodData method = groups.get(bestKey).get(0);
            log.info("dexkit: structural match -> " + bestKey);
            return method;
        }
        return null;
    }

    private static MethodData firstHookable(List<MethodData> methods) {
        for (MethodData method : methods) {
            if (BOOLEAN.equals(method.getReturnTypeName())
                    && method.getParamCount() >= MIN_PARAMS
                    && method.getParamTypeNames().contains(STRING)) {
                return method;
            }
        }
        return null;
    }

    private static MethodData pickBest(List<MethodData> methods) {
        MethodData best = null;
        int bestScore = Integer.MIN_VALUE;
        for (MethodData method : methods) {
            int score = scoreClass(method.getDeclaredClassName());
            if (score > bestScore) {
                bestScore = score;
                best = method;
            }
        }
        return best;
    }

    private static ConfigHit findConfig(DexKitBridge bridge, LogSink log) {
        // 1) 名单方法名还在
        List<MethodData> filters = bridge.findMethod(FindMethod.create().matcher(
                MethodMatcher.create()
                        .name(TargetResolver.LEGACY_FILTER_METHOD)
                        .returnType(BOOLEAN)
                        .paramTypes(STRING)));
        if (!filters.isEmpty()) {
            MethodData filter = filters.get(0);
            log.info("dexkit: filter method match -> " + filter.getDeclaredClassName()
                    + "#" + filter.getMethodName());
            return new ConfigHit(filter.getDeclaredClassName(), filter.getMethodName());
        }

        // 2) 类名里还有 AppStartupConfig
        List<ClassData> named = bridge.findClass(FindClass.create().matcher(
                ClassMatcher.create().className("AppStartupConfig", StringMatchType.Contains, true)));
        for (ClassData clazz : named) {
            for (MethodData method : clazz.getMethods()) {
                if (isStringBoolean(method)) {
                    log.info("dexkit: config class match -> " + clazz.getName()
                            + "#" + method.getMethodName());
                    return new ConfigHit(clazz.getName(), method.getMethodName());
                }
            }
        }
        return null;
    }

    private static boolean isStringBoolean(MethodData method) {
        return BOOLEAN.equals(method.getReturnTypeName())
                && method.getParamCount() == 1
                && STRING.equals(method.getParamTypeNames().get(0));
    }

    private static int scoreClass(String className) {
        String lower = className.toLowerCase(Locale.ROOT);
        int score = 0;
        if (lower.contains("bootpressure")) {
            score += 50;
        }
        if (lower.startsWith("com.android.server.am")) {
            score += 10;
        }
        if (lower.startsWith("com.oplus") || lower.startsWith("com.coloros")) {
            score += 2;
        }
        return score;
    }

    private static final class ConfigHit {
        final String className;
        final String filterName;

        ConfigHit(String className, String filterName) {
            this.className = className;
            this.filterName = filterName;
        }
    }
}
