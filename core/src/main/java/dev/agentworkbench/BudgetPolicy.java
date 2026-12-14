package dev.agentworkbench;

import java.util.Map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.str;

/**
 * 根预算包含全部模型调用；普通开发不能占用剩余审查预留。
 */
public final class BudgetPolicy {
    private BudgetPolicy() { }

    public static boolean acquire(Map<String, Object> budget, boolean verification) {
        int remaining = remainingCalls(budget);
        if (remaining == 0 || (!verification && remaining <= unusedReserve(budget))) {
            return false;
        }
        budget.put("usedCalls", num(budget, "usedCalls", 0) + 1);
        String field = verification ? "usedReservedCalls" : "usedDevelopmentCalls";
        budget.put(field, num(budget, field, 0) + 1);
        refreshBalances(budget);
        return true;
    }

    /**
     * 根余额按累计调用计算，开发额度只扣除尚未使用的验证预留。
     */
    static void refreshBalances(Map<String, Object> budget) {
        budget.put("remainingCalls", remainingCalls(budget));
        budget.put("developmentAvailable", developmentAvailable(budget));
    }

    /**
     * 按实际调用重算开发余额，兼容未保存派生余额的历史任务。
     */
    static int developmentAvailable(Map<String, Object> budget) {
        return Math.max(0, remainingCalls(budget) - unusedReserve(budget));
    }

    private static int remainingCalls(Map<String, Object> budget) {
        return Math.max(0, num(budget, "maxCalls", 128) - num(budget, "usedCalls", 0));
    }

    private static int unusedReserve(Map<String, Object> budget) {
        return Math.max(0, num(budget, "reserveCalls", 6) - num(budget, "usedReservedCalls", 0));
    }

    public static boolean matchesLocks(Map<String, Object> route, Map<String, Object> locks) {
        for (String key : new String[] {"engine", "model", "provider", "routeId"}) {
            String locked = str(locks, key);
            String actual = str(route, "routeId".equals(key) ? "id" : key);
            if (!locked.isBlank() && !locked.equals(actual)) { return false; }
        }
        return true;
    }
}
