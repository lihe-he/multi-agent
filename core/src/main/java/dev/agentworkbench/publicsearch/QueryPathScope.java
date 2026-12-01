package dev.agentworkbench.publicsearch;

import java.util.List;

/**
 * 祖先判断只作保守剪枝；实际文件仍由原 read/search glob 逐层核验。
 */
final class QueryPathScope {
    private QueryPathScope() { }

    static boolean relative(String value, boolean root) {
        if (value == null) return false;
        if (root && value.isEmpty()) return true;
        if (value.isBlank() || value.startsWith("/") || value.contains("\\") || value.contains(":")) return false;
        for (String part : value.split("/", -1)) if (part.isBlank() || part.equals(".") || part.equals("..")) return false;
        try { QueryAuthorityJson.unicode(value); }
        catch (RuntimeException exception) { return false; }
        return value.codePoints().noneMatch(Character::isISOControl);
    }

    static boolean mayDescend(List<List<String>> layers, String directory) {
        if (!relative(directory, true)) return false;
        if (directory.isEmpty()) return true;
        return layers.stream().allMatch(layer -> layer.stream().anyMatch(pattern -> possible(pattern, directory)));
    }

    private static boolean possible(String pattern, String directory) {
        if (pattern.equals("**") || pattern.equals(".")) return true;
        if (pattern.endsWith("/")) return related(directory, pattern.substring(0, pattern.length() - 1));
        int firstGlob = -1;
        for (int index = 0; index < pattern.length(); index++) {
            if ("*?[{".indexOf(pattern.charAt(index)) >= 0) { firstGlob = index; break; }
        }
        if (firstGlob < 0) return startsWith(pattern, directory + "/");
        int slash = pattern.lastIndexOf('/', firstGlob);
        return slash < 0 || related(directory, pattern.substring(0, slash));
    }

    private static boolean related(String directory, String prefix) {
        return prefix.isEmpty() || directory.equalsIgnoreCase(prefix) || startsWith(directory, prefix + "/") || startsWith(prefix, directory + "/");
    }

    private static boolean startsWith(String value, String prefix) {
        return value.length() >= prefix.length() && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }
}
