package com.fixstartup.oplusbp;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fixstartup.oplusbp.resolve.LogSink;
import com.fixstartup.oplusbp.resolve.TargetResolver;
import com.fixstartup.oplusbp.resolve.TargetSpec;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class BootPressureUnlockModule extends XposedModule implements LogSink {

    private static final String TAG = "OplusBPUnlock";

    private static final String LIST_FIELD_HINT = "mAutoStartUserList";

    private final AtomicBoolean installed = new AtomicBoolean(false);

    private volatile Method getInstanceMethod;
    private volatile Field instanceField;
    private volatile Method isInAutoStartUserListMethod;
    private volatile Field autoStartUserListField;
    private volatile Object configInstance;
    private volatile boolean listDumped = false;
    private volatile boolean checkErrorLogged = false;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            info("module loaded: process=" + param.getProcessName()
                    + " systemServer=" + param.isSystemServer()
                    + " framework=" + getFrameworkName() + " " + getFrameworkVersion()
                    + " api=" + getApiVersion());
        } catch (Throwable t) {
            error("onModuleLoaded failed", t);
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        install(param.getClassLoader(), "onSystemServerStarting");
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if ("android".equals(param.getPackageName())) {
            install(param.getDefaultClassLoader(), "onPackageLoaded(android)");
        }
    }

    private void install(ClassLoader cl, String from) {
        if (cl == null) {
            error("install(" + from + "): null classloader, skip", null);
            return;
        }
        if (!installed.compareAndSet(false, true)) {
            return;
        }

        info("installing hooks from " + from);

        TargetSpec spec = TargetResolver.resolve(cl, this);
        if (spec == null) {
            installed.set(false);
            error("no hook target resolved, module stays inactive", null);
            return;
        }

        boolean hooked = false;
        try {
            Class<?> holder = Class.forName(spec.holderClassName, false, cl);
            hooked = hookBroadcastDelay(holder, spec.holderMethodName);
        } catch (Throwable t) {
            error("hook " + spec.holderClassName + " failed", t);
        }

        boolean configBound = bindConfig(cl, spec);

        info("hooks installed: delayBroadcast=" + hooked + " autoStartList=" + configBound
                + " via=" + spec.strategy);

        if (!hooked || !configBound) {
            installed.set(false);
            error("hook installation incomplete (see messages above)", null);
        }
    }

    /**
     * 绑定自启动名单：查找 filter 方法、单例入口（静态工厂或静态字段）与集合字段。
     * 拿不到名单就无法判断“该不该放行”，此时宁可放弃安装也不做全局放行。
     */
    private boolean bindConfig(ClassLoader cl, TargetSpec spec) {
        if (spec.configClassName == null || spec.configFilterName == null) {
            error("no auto-start list class resolved, refuse to hook", null);
            return false;
        }
        try {
            Class<?> config = Class.forName(spec.configClassName, false, cl);

            Method filter = null;
            for (Method method : config.getDeclaredMethods()) {
                if (method.getName().equals(spec.configFilterName)
                        && method.getReturnType() == boolean.class
                        && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == String.class) {
                    filter = method;
                    break;
                }
            }
            if (filter == null) {
                error("filter method " + spec.configFilterName + "(String) not found in "
                        + config.getName(), null);
                return false;
            }
            filter.setAccessible(true);
            isInAutoStartUserListMethod = filter;

            getInstanceMethod = findStaticFactory(config);
            instanceField = findStaticInstanceField(config);
            if (getInstanceMethod == null && instanceField == null) {
                error("no static singleton accessor in " + config.getName(), null);
                return false;
            }
            autoStartUserListField = findCollectionField(config);
            return true;
        } catch (Throwable t) {
            error("bind " + spec.configClassName + " failed", t);
            return false;
        }
    }

    private boolean hookBroadcastDelay(Class<?> holder, String methodName) {
        boolean hooked = false;
        for (Method method : holder.getDeclaredMethods()) {
            if (!methodName.equals(method.getName()) || method.getReturnType() != boolean.class) {
                continue;
            }
            final int pkgIndex = firstStringParamIndex(method);
            if (pkgIndex < 0) {
                continue;
            }
            hook(method).setPriority(PRIORITY_HIGHEST).intercept(chain -> {
                try {
                    Object arg = chain.getArg(pkgIndex);
                    if (arg instanceof String) {
                        String pkg = packageOf((String) arg);
                        if (isAutoStartPackage(pkg)) {
                            info("skip boot-pressure delay: " + pkg);
                            return Boolean.FALSE;
                        }
                    }
                } catch (Throwable t) {
                    error("broadcastDelay hook body failed", t);
                }
                return chain.proceed();
            });
            hooked = true;
            info("hooked " + holder.getName() + "#" + method.getName() + describe(method)
                    + " pkgArg=" + pkgIndex);
        }
        return hooked;
    }

    private static int firstStringParamIndex(Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i] == String.class) {
                return i;
            }
        }
        return -1;
    }

    private static Method findStaticFactory(Class<?> config) {
        for (Method method : config.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                    && method.getParameterCount() == 0
                    && config.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    private static Field findStaticInstanceField(Class<?> config) {
        for (Field field : config.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    && config.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    private static Field findCollectionField(Class<?> config) {
        Field fallback = null;
        for (Field field : config.getDeclaredFields()) {
            if (!Collection.class.isAssignableFrom(field.getType())) {
                continue;
            }
            if (LIST_FIELD_HINT.equals(field.getName())) {
                field.setAccessible(true);
                return field;
            }
            if (fallback == null) {
                fallback = field;
            }
        }
        if (fallback != null) {
            fallback.setAccessible(true);
        }
        return fallback;
    }

    private static String packageOf(String processName) {
        int i = processName.indexOf(':');
        return i > 0 ? processName.substring(0, i) : processName;
    }

    private boolean isAutoStartPackage(String pkg) {
        Method check = isInAutoStartUserListMethod;
        if (check == null) {
            return false;
        }
        Object instance = configInstance;
        if (instance == null) {
            synchronized (this) {
                instance = configInstance;
                if (instance == null) {
                    try {
                        if (getInstanceMethod != null) {
                            instance = getInstanceMethod.invoke(null);
                        } else if (instanceField != null) {
                            instance = instanceField.get(null);
                        }
                        configInstance = instance;
                    } catch (Throwable t) {
                        logCheckErrorOnce(t);
                        return false;
                    }
                    dumpAutoStartList(instance);
                }
            }
        }
        if (instance == null) {
            return false;
        }
        try {
            Object result = check.invoke(instance, pkg);
            return Boolean.TRUE.equals(result);
        } catch (Throwable t) {
            logCheckErrorOnce(t);
            return false;
        }
    }

    private void dumpAutoStartList(Object instance) {
        if (listDumped || autoStartUserListField == null || instance == null) {
            return;
        }
        listDumped = true;
        try {
            Object value = autoStartUserListField.get(instance);
            info(LIST_FIELD_HINT + " (" + sizeOf(value) + "): " + value);
        } catch (Throwable t) {
            error("dump " + LIST_FIELD_HINT + " failed", t);
        }
    }

    private static int sizeOf(Object collection) {
        if (collection instanceof Collection) {
            return ((Collection<?>) collection).size();
        }
        return -1;
    }

    private void logCheckErrorOnce(Throwable t) {
        if (!checkErrorLogged) {
            checkErrorLogged = true;
            error("isInAutoStartUserList failed", t);
        }
    }

    private static String describe(Method method) {
        StringBuilder sb = new StringBuilder("(");
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getSimpleName());
        }
        return sb.append(")Z").toString();
    }

    @Override
    public void info(String message) {
        try {
            log(Log.INFO, TAG, message);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void warn(String message, Throwable throwable) {
        error(message, throwable);
    }

    private void error(String message, Throwable t) {
        try {
            log(Log.ERROR, TAG, message, t);
        } catch (Throwable ignored) {
        }
    }
}
