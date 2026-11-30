package com.fz.autotask.core;

import java.util.ArrayList;
import java.util.List;

/** 模块总表：整个 App 的「插件」清单就在这里。 */
public final class ModuleRegistry {

    private static final List<Module> MODULES = new ArrayList<Module>();

    static {
        // ↓↓↓ 接入新模块 = 在这里加一行 ↓↓↓
        MODULES.add(new com.fz.autotask.modules.workbuddy.WorkBuddyModule());
        MODULES.add(new com.fz.autotask.modules.workbuddy.TravelModule());
        MODULES.add(new com.fz.autotask.modules.workbuddy.ActivityModule());
        // 成长计划（兑换/盲盒/抽奖/任务领奖）不是独立模块：它是 WorkBuddy 模块的子任务，
        // 由 WorkBuddyModule 内部调用，注册到这里会让首页多出一张不该有的卡片。
        MODULES.add(new com.fz.autotask.modules.doubao.DoubaoModule());
        MODULES.add(new com.fz.autotask.modules.demo.DemoModule());
        // ↑↑↑ 接入新模块 = 在这里加一行 ↑↑↑
    }

    private ModuleRegistry() {
    }

    public static List<Module> all() {
        return MODULES;
    }

    public static Module byId(String id) {
        for (Module m : MODULES) {
            if (m.id().equals(id)) {
                return m;
            }
        }
        return null;
    }
}
