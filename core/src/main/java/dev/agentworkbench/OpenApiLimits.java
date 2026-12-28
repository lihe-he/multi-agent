package dev.agentworkbench;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 以调用双方实际可接受的取值比较边界。预警只返回限制类别，不带原始数值。
 */
record OpenApiLimits(Numeric numbers, Size length, Size items, Size properties, boolean uniqueItems) {
    private static final int MAX_DIGITS = 512;
    private static final Size ANY_SIZE = new Size(BigDecimal.ZERO, null);
    private static final Numeric ANY_NUMBER = new Numeric(null, null, null);
    static final OpenApiLimits UNRESTRICTED = new OpenApiLimits(ANY_NUMBER, ANY_SIZE, ANY_SIZE, ANY_SIZE, false);

    static OpenApiLimits read(Map<?, ?> node, boolean version31, Set<String> types) {
        Numeric numbers = Numeric.read(node, version31, types.contains("integer") && !types.contains("number"));
        Size length = Size.read(node, "Length");
        Size items = Size.read(node, "Items");
        Size properties = Size.read(node, "Properties");
        boolean unique = OpenApiContract.flag(node, "uniqueItems");
        return new OpenApiLimits(types.contains("integer") ? numbers : ANY_NUMBER,
            types.contains("string") ? length : ANY_SIZE, types.contains("array") ? items : ANY_SIZE,
            types.contains("object") ? properties : ANY_SIZE, types.contains("array") && unique);
    }

    /**
     * 请求由新接口接收，响应由原客户端接收。仅比较发送方可能提供的类型。
     */
    String restrictionsOn(OpenApiLimits offered, Set<String> offeredTypes, Set<String> values, int requiredProperties) {
        List<String> changes = new ArrayList<>();
        if (!values.isEmpty()) {
            // 已支持的枚举只有字符串。判断每个可达长度，避免把不影响枚举的限长调整当作冲突。
            if (offeredTypes.contains("string") && !length.equals(ANY_SIZE)) {
                Size lengths = offered.length.enumLengths(values);
                if (lengths != null) length.compare(lengths, "字符串长度", changes);
            }
            return String.join("、", changes);
        }
        if (offeredTypes.contains("integer")) numbers.compare(offered.numbers, changes);
        if (offeredTypes.contains("string")) length.compare(offered.length, "字符串长度", changes);
        if (offeredTypes.contains("array")) {
            items.compare(offered.items, "数组元素数量", changes);
            if (uniqueItems && !offered.uniqueItems && offered.items.allowsDuplicates()) changes.add("数组元素唯一性");
        }
        if (offeredTypes.contains("object")) {
            BigDecimal minimum = offered.properties.minimum.max(BigDecimal.valueOf(requiredProperties));
            properties.compare(new Size(minimum, offered.properties.maximum), "对象属性数量", changes);
        }
        return String.join("、", changes);
    }

    private static BigDecimal decimal(Map<?, ?> node, String key) {
        if (!node.containsKey(key)) return null;
        if (!(node.get(key) instanceof Number number)) throw new IllegalArgumentException("接口模型的边界必须为数字");
        BigDecimal value = number instanceof BigDecimal exact ? exact : new BigDecimal(number.toString());
        // 指数形式的短文本也可能要求展开极大的十进制整数。
        if (value.precision() > MAX_DIGITS || Math.abs((long) value.scale()) > MAX_DIGITS) {
            throw new IllegalArgumentException("接口数值精度或小数位数超过核对上限");
        }
        return value.stripTrailingZeros();
    }

    private record Size(BigDecimal minimum, BigDecimal maximum) {
        static Size read(Map<?, ?> node, String suffix) {
            BigDecimal minimum = decimal(node, "min" + suffix);
            BigDecimal maximum = decimal(node, "max" + suffix);
            if (minimum == null) minimum = BigDecimal.ZERO;
            if (minimum.scale() > 0 || minimum.signum() < 0
                    || maximum != null && (maximum.scale() > 0 || maximum.compareTo(minimum) < 0)) {
                throw new IllegalArgumentException("接口长度与数量限制必须为非负整数，且上限不能低于下限");
            }
            return new Size(minimum, maximum);
        }

        boolean allowsDuplicates() {
            return maximum == null || maximum.compareTo(BigDecimal.ONE) > 0;
        }

        Size enumLengths(Set<String> values) {
            int smallest = Integer.MAX_VALUE;
            int largest = -1;
            for (String value : values) {
                int length = value.codePointCount(0, value.length());
                BigDecimal size = BigDecimal.valueOf(length);
                if (size.compareTo(minimum) < 0 || maximum != null && size.compareTo(maximum) > 0) continue;
                smallest = Math.min(smallest, length);
                largest = Math.max(largest, length);
            }
            return largest < 0 ? null : new Size(BigDecimal.valueOf(smallest), BigDecimal.valueOf(largest));
        }

        void compare(Size offered, String label, List<String> changes) {
            if (minimum.compareTo(offered.minimum) > 0) changes.add(label + "下限");
            if (maximum != null && (offered.maximum == null || maximum.compareTo(offered.maximum) < 0)) {
                changes.add(label + "上限");
            }
        }
    }

    private record Bound(BigDecimal value, boolean exclusive) {
        static Bound read(Map<?, ?> node, boolean version31, boolean lower) {
            String name = lower ? "minimum" : "maximum";
            String exclusiveKey = lower ? "exclusiveMinimum" : "exclusiveMaximum";
            BigDecimal inclusive = decimal(node, name);
            if (!version31) {
                boolean exclusive = OpenApiContract.flag(node, exclusiveKey);
                if (exclusive && inclusive == null) throw new IllegalArgumentException("接口排他标记缺少对应的数值边界");
                return inclusive == null ? null : new Bound(inclusive, exclusive);
            }
            BigDecimal exclusive = decimal(node, exclusiveKey);
            Bound closed = inclusive == null ? null : new Bound(inclusive, false);
            Bound open = exclusive == null ? null : new Bound(exclusive, true);
            return tighter(open, closed, lower) ? open : closed;
        }

        static boolean tighter(Bound limit, Bound other, boolean lower) {
            if (limit == null) return false;
            if (other == null) return true;
            int comparison = limit.value.compareTo(other.value);
            if (comparison == 0) return limit.exclusive && !other.exclusive;
            return lower ? comparison > 0 : comparison < 0;
        }

        static Bound reachable(Bound bound, BigDecimal step, boolean lower) {
            if (bound == null || step == null) return bound;
            RoundingMode rounding = lower ? RoundingMode.CEILING : RoundingMode.FLOOR;
            BigDecimal value = bound.value.divide(step, 0, rounding).multiply(step);
            if (bound.exclusive && value.compareTo(bound.value) == 0) {
                value = lower ? value.add(step) : value.subtract(step);
            }
            return new Bound(value, false);
        }
    }

    private record Numeric(Bound minimum, Bound maximum, BigDecimal step) {
        static Numeric read(Map<?, ?> node, boolean version31, boolean integers) {
            BigDecimal step = decimal(node, "multipleOf");
            if (step != null && step.signum() <= 0) throw new IllegalArgumentException("接口数值的倍数必须大于零");
            if (integers) step = integerStep(step);
            Bound lower = Bound.reachable(Bound.read(node, version31, true), step, true);
            Bound upper = Bound.reachable(Bound.read(node, version31, false), step, false);
            if (lower != null && upper != null) {
                int order = lower.value.compareTo(upper.value);
                if (order > 0 || order == 0 && (lower.exclusive || upper.exclusive)) {
                    throw new IllegalArgumentException("接口数值边界与倍数之间没有可用取值");
                }
            }
            return new Numeric(lower, upper, step);
        }

        /**
         * 整数必须是最简分数分子的倍数，例如 1.5 的整数倍中只有 3 的倍数是整数。
         */
        private static BigDecimal integerStep(BigDecimal step) {
            if (step == null) return BigDecimal.ONE;
            if (step.scale() <= 0) return step;
            BigInteger numerator = step.unscaledValue();
            BigInteger denominator = BigInteger.TEN.pow(step.scale());
            return new BigDecimal(numerator.divide(numerator.gcd(denominator)));
        }

        void compare(Numeric offered, List<String> changes) {
            if (Bound.tighter(minimum, offered.minimum, true)) changes.add("数值下限");
            if (Bound.tighter(maximum, offered.maximum, false)) changes.add("数值上限");
            if (step == null) return;
            BigDecimal multiple = offered.step;
            if (offered.minimum != null && offered.maximum != null
                    && offered.minimum.value.compareTo(offered.maximum.value) == 0) {
                multiple = offered.minimum.value;
            }
            if (multiple == null || multiple.remainder(step).signum() != 0) changes.add("数值倍数");
        }
    }
}
