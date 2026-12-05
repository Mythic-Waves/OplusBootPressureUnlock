package com.fixstartup.oplusbp.resolve;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 目标解析：先按已知名字反射，失败后交给 DexKit，最后用内置的纯 Java DEX 扫描器兜底。
 *
 * <p>每一条解析路径产出的 {@link TargetSpec} 都会再做一次反射校验（类存在、方法存在且可 hook），
 * 校验不过就继续下一个候选，最坏情况是整体放弃（模块不装 hook，行为与未安装一致）。
 */
public final class TargetResolver {

    /** ColorOS 17 上的已知类名，OTA 后可能变化。 */
    public static final String LEGACY_HOLDER_CLASS = "com.android.server.am.OplusBootPressureHolder";
    public static final String LEGACY_CONFIG_CLASS = "com.android.server.am.OplusAppStartupConfig";
    public static final String LEGACY_HOLDER_METHOD = "delayStartProcessForBroadcast";
    public static final String LEGACY_FILTER_METHOD = "isInAutoStartUserList";

    /** 目标方法一般有 6 / 8 个参数（两个重载），给 OTA 留一点余量。 */
    private static final int MIN_HOOK_PARAMS = 5;
    private static final int MAX_HOOK_PARAMS = 9;

    private TargetResolver() {
    }

    /**
     * 依次尝试 legacy → DexKit → 内置扫描器，返回第一个通过反射校验的目标。
     *
     * @return 解析结果；全部失败时返回 null
     */
    public static TargetSpec resolve(ClassLoader classLoader, LogSink log) {
        TargetSpec legacy = resolveLegacy(classLoader);
        if (legacy != null) {
            log.info("resolved by legacy names: " + legacy);
            return legacy;
        }

        TargetSpec dexKit = null;
        try {
            dexKit = DexKitResolver.resolve(classLoader, log);
        } catch (Throwable t) {
            log.warn("dexkit path unavailable", t);
        }
        if (dexKit != null && verify(classLoader, dexKit, log)) {
            return dexKit;
        }

        TargetSpec scanned = null;
        try {
            scanned = scanCandidates(log);
        } catch (Throwable t) {
            log.warn("built-in scanner failed", t);
        }
        if (scanned != null && verify(classLoader, scanned, log)) {
            return scanned;
        }

        log.warn("no hook target resolved (ROM layout changed beyond our heuristics?)", null);
        return null;
    }

    /** 只跑内置扫描器（单测与离线排查用，不需要 DexKit）。 */
    public static TargetSpec resolveFromDexFiles(List<File> files, LogSink log) {
        for (File file : files) {
            try {
                List<DexScanner.ClassInfo> classes = DexScanner.scanContainer(file);
                TargetSpec spec = fromClasses(classes, "scanner:" + file.getName(), log);
                if (spec != null) {
                    return spec;
                }
            } catch (Throwable t) {
                log.warn("scan failed: " + file, t);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- legacy

    private static TargetSpec resolveLegacy(ClassLoader classLoader) {
        try {
            Class<?> holder = Class.forName(LEGACY_HOLDER_CLASS, false, classLoader);
            if (!hasHookableMethod(holder, LEGACY_HOLDER_METHOD)) {
                return null;
            }
            Class<?> config = Class.forName(LEGACY_CONFIG_CLASS, false, classLoader);
            if (!hasStringBooleanMethod(config, LEGACY_FILTER_METHOD)) {
                return null;
            }
            return new TargetSpec(holder.getName(), LEGACY_HOLDER_METHOD,
                    config.getName(), LEGACY_FILTER_METHOD, "legacy");
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------ validation

    /** 反射校验：类和方法真的存在，且签名符合 hook 要求。 */
    static boolean verify(ClassLoader classLoader, TargetSpec spec, LogSink log) {
        try {
            Class<?> holder = Class.forName(spec.holderClassName, false, classLoader);
            if (!hasHookableMethod(holder, spec.holderMethodName)) {
                log.warn("reject " + spec + ": no boolean " + spec.holderMethodName
                        + "(..., String, ...) in " + spec.holderClassName, null);
                return false;
            }
            if (spec.configClassName == null || spec.configFilterName == null) {
                log.warn("reject " + spec + ": auto-start filter not resolved", null);
                return false;
            }
            Class<?> config = Class.forName(spec.configClassName, false, classLoader);
            if (!hasStringBooleanMethod(config, spec.configFilterName)) {
                log.warn("reject " + spec + ": no " + spec.configFilterName
                        + "(String)Z in " + spec.configClassName, null);
                return false;
            }
            log.info("resolved by " + spec.strategy + ": " + spec);
            return true;
        } catch (Throwable t) {
            log.warn("reject " + spec, t);
            return false;
        }
    }

    static boolean hasHookableMethod(Class<?> holder, String methodName) {
        for (Method method : holder.getDeclaredMethods()) {
            if (method.getName().equals(methodName)
                    && method.getReturnType() == boolean.class
                    && firstStringParamIndex(method) >= 0) {
                return true;
            }
        }
        return false;
    }

    static boolean hasStringBooleanMethod(Class<?> type, String methodName) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(methodName)
                    && method.getReturnType() == boolean.class
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == String.class) {
                return true;
            }
        }
        return false;
    }

    static int firstStringParamIndex(Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i] == String.class) {
                return i;
            }
        }
        return -1;
    }

    static boolean isCollectionType(Class<?> type) {
        return java.util.Collection.class.isAssignableFrom(type)
                || java.util.Map.class.isAssignableFrom(type);
    }

    // ------------------------------------------------------------- container

    /** 可能存放 ColorOS 开机调度类的 jar，按优先级排列。 */
    public static List<File> candidateContainers() {
        Set<File> out = new LinkedHashSet<>();
        addIfFile(out, new File("/system/framework/oplus-services.jar"));
        File frameworkDir = new File("/system/framework");
        String[] names = frameworkDir.list();
        if (names != null) {
            for (String name : names) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".jar")) {
                    continue;
                }
                if (lower.contains("oplus") && lower.contains("services")) {
                    addIfFile(out, new File(frameworkDir, name));
                } else if (lower.equals("services.jar")) {
                    addIfFile(out, new File(frameworkDir, name));
                } else if (lower.contains("oplus-framework")) {
                    addIfFile(out, new File(frameworkDir, name));
                } else if (lower.equals("framework.jar")) {
                    addIfFile(out, new File(frameworkDir, name));
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static void addIfFile(Set<File> out, File file) {
        if (file.isFile()) {
            out.add(file);
        }
    }

    private static TargetSpec scanCandidates(LogSink log) {
        List<File> containers = candidateContainers();
        if (containers.isEmpty()) {
            log.warn("no framework jar found to scan", null);
            return null;
        }
        return resolveFromDexFiles(containers, log);
    }

    // ------------------------------------------------------------ heuristics

    /** 从已解析的类表里挑出 hook 目标与自启动名单类。 */
    static TargetSpec fromClasses(List<DexScanner.ClassInfo> classes, String strategy, LogSink log) {
        DexScanner.ClassInfo holder = null;
        DexScanner.MethodInfo holderMethod = null;

        // 1) 方法名还在（类被挪走/改了包名）
        int bestScore = Integer.MIN_VALUE;
        for (DexScanner.ClassInfo clazz : classes) {
            for (DexScanner.MethodInfo method : clazz.methods) {
                if (LEGACY_HOLDER_METHOD.equals(method.name) && method.returnsBoolean()) {
                    int score = scoreClass(clazz.javaName());
                    if (score > bestScore) {
                        bestScore = score;
                        holder = clazz;
                        holderMethod = method;
                    }
                }
            }
        }

        // 2) 类名里还有 BootPressure
        if (holder == null) {
            for (DexScanner.ClassInfo clazz : classes) {
                if (!clazz.javaName().toLowerCase(Locale.ROOT).contains("bootpressure")) {
                    continue;
                }
                for (DexScanner.MethodInfo method : clazz.methods) {
                    if (method.returnsBoolean() && method.paramCount() >= MIN_HOOK_PARAMS
                            && method.hasStringParam()) {
                        int score = scoreClass(clazz.javaName()) + method.paramCount();
                        if (score > bestScore) {
                            bestScore = score;
                            holder = clazz;
                            holderMethod = method;
                        }
                    }
                }
            }
        }

        // 3) 结构匹配：同名重载 + boolean 返回 + 含 String 参数
        if (holder == null) {
            List<Candidate> candidates = new ArrayList<>();
            for (DexScanner.ClassInfo clazz : classes) {
                for (DexScanner.MethodInfo method : clazz.methods) {
                    if (!method.returnsBoolean()
                            || method.paramCount() < MIN_HOOK_PARAMS
                            || method.paramCount() > MAX_HOOK_PARAMS
                            || !method.hasStringParam()) {
                        continue;
                    }
                    int overloads = 0;
                    for (DexScanner.MethodInfo other : clazz.methods) {
                        if (other.name.equals(method.name) && other.returnsBoolean()) {
                            overloads++;
                        }
                    }
                    if (overloads >= 2) {
                        candidates.add(new Candidate(clazz, method, scoreClass(clazz.javaName()) * 10 + overloads));
                    }
                }
            }
            candidates.sort((a, b) -> Integer.compare(b.score, a.score));
            if (!candidates.isEmpty()) {
                for (int i = 0; i < Math.min(3, candidates.size()); i++) {
                    log.info("structural candidate: " + candidates.get(i).clazz.javaName()
                            + "#" + candidates.get(i).method.toString());
                }
                holder = candidates.get(0).clazz;
                holderMethod = candidates.get(0).method;
            }
        }

        DexScanner.ClassInfo config = null;
        String filterName = null;

        // 1) 名单方法名还在（多个同名时按类名提示挑更像名单类的那个）
        int bestFilterScore = Integer.MIN_VALUE;
        for (DexScanner.ClassInfo clazz : classes) {
            for (DexScanner.MethodInfo method : clazz.methods) {
                if (LEGACY_FILTER_METHOD.equals(method.name) && isStringBoolean(method)) {
                    int score = scoreConfigClass(clazz.javaName(), method.name);
                    if (score > bestFilterScore) {
                        bestFilterScore = score;
                        config = clazz;
                        filterName = method.name;
                    }
                }
            }
        }

        // 2) 类名里还有 AppStartupConfig
        if (config == null) {
            for (DexScanner.ClassInfo clazz : classes) {
                if (!clazz.javaName().toLowerCase(Locale.ROOT).contains("appstartupconfig")) {
                    continue;
                }
                for (DexScanner.MethodInfo method : clazz.methods) {
                    if (isStringBoolean(method)) {
                        config = clazz;
                        filterName = method.name;
                        break;
                    }
                }
                if (config != null) {
                    break;
                }
            }
        }

        // 3) 结构匹配：(String)Z + 集合类型字段
        if (config == null) {
            int bestConfigScore = Integer.MIN_VALUE;
            for (DexScanner.ClassInfo clazz : classes) {
                boolean collectionField = false;
                for (DexScanner.FieldInfo field : clazz.fields) {
                    String type = DexScanner.className(field.type);
                    if (type != null && (type.contains("Set") || type.contains("List")
                            || type.contains("Map") || field.type.startsWith("[Ljava/lang/String;"))) {
                        collectionField = true;
                        break;
                    }
                }
                if (!collectionField) {
                    continue;
                }
                for (DexScanner.MethodInfo method : clazz.methods) {
                    if (!isStringBoolean(method)) {
                        continue;
                    }
                    int score = scoreConfigClass(clazz.javaName(), method.name);
                    if (score > bestConfigScore) {
                        bestConfigScore = score;
                        config = clazz;
                        filterName = method.name;
                    }
                }
            }
        }

        if (holder == null || holderMethod == null || config == null || filterName == null) {
            log.info("scan " + strategy + ": holder=" + (holder == null ? "?" : holder.javaName())
                    + " config=" + (config == null ? "?" : config.javaName()));
            return null;
        }
        return new TargetSpec(holder.javaName(), holderMethod.name,
                config.javaName(), filterName, strategy);
    }

    private static boolean isStringBoolean(DexScanner.MethodInfo method) {
        return method.returnsBoolean() && method.paramCount() == 1
                && "Ljava/lang/String;".equals(method.paramTypes[0]);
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

    private static int scoreConfigClass(String className, String methodName) {
        String lower = className.toLowerCase(Locale.ROOT);
        String method = methodName.toLowerCase(Locale.ROOT);
        int score = 0;
        if (lower.contains("appstartupconfig") || lower.contains("startupconfig")) {
            score += 40;
        }
        if (lower.contains("autostart")) {
            score += 20;
        }
        if (lower.contains("startup")) {
            score += 10;
        }
        if (lower.startsWith("com.android.server.am")) {
            score += 5;
        }
        if (method.contains("autostart")) {
            score += 30;
        }
        if (method.contains("startup")) {
            score += 10;
        }
        return score;
    }

    private static final class Candidate {
        final DexScanner.ClassInfo clazz;
        final DexScanner.MethodInfo method;
        final int score;

        Candidate(DexScanner.ClassInfo clazz, DexScanner.MethodInfo method, int score) {
            this.clazz = clazz;
            this.method = method;
            this.score = score;
        }
    }

    /** 供 DexKit 实现复用：把类名转成反射可用的名字后做一次粗略校验。 */
    static boolean isStaticNoArgFactory(Class<?> type, Method method) {
        return Modifier.isStatic(method.getModifiers())
                && method.getParameterCount() == 0
                && type.isAssignableFrom(method.getReturnType());
    }
}
