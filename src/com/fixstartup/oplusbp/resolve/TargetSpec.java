package com.fixstartup.oplusbp.resolve;

/**
 * 解析出来的 hook 目标：类/方法名可能来自硬编码、DexKit 搜索或内置扫描器。
 * 这里只存名字，真正的反射校验由 {@link TargetResolver} 完成。
 */
public final class TargetSpec {

    /** hook 目标类（点号形式，如 com.android.server.am.OplusBootPressureHolder）。 */
    public final String holderClassName;

    /** 目标方法名（可能已被混淆成 a/b/c）。 */
    public final String holderMethodName;

    /** 自启动名单类，可为 null（为 null 时模块拒绝安装 hook）。 */
    public final String configClassName;

    /** 名单查询方法名，如 isInAutoStartUserList。 */
    public final String configFilterName;

    /** 解析来源，仅用于日志：legacy / dexkit:<file> / scanner:<file>。 */
    public final String strategy;

    public TargetSpec(String holderClassName, String holderMethodName,
                      String configClassName, String configFilterName, String strategy) {
        this.holderClassName = holderClassName;
        this.holderMethodName = holderMethodName;
        this.configClassName = configClassName;
        this.configFilterName = configFilterName;
        this.strategy = strategy;
    }

    @Override
    public String toString() {
        return "TargetSpec{" + holderClassName + "#" + holderMethodName
                + ", config=" + configClassName + "#" + configFilterName
                + ", via=" + strategy + '}';
    }
}
