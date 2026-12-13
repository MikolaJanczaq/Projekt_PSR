package core.launcher.server.console;

import java.util.List;

/**
 * Lightweight fixed-width ASCII table and value formatter for the operator CLI console.
 */
public final class TableFormatter {

    private TableFormatter() {
    }

    public static String format(List<String> headers, List<List<String>> rows) {
        int colCount = headers.size();
        int[] widths = new int[colCount];

        for (int c = 0; c < colCount; c++) {
            widths[c] = safe(headers.get(c)).length();
        }
        for (List<String> row : rows) {
            for (int c = 0; c < colCount && c < row.size(); c++) {
                int len = safe(row.get(c)).length();
                if (len > widths[c]) {
                    widths[c] = len;
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        appendRow(sb, headers, widths);
        appendSeparator(sb, widths);
        for (List<String> row : rows) {
            appendRow(sb, row, widths);
        }
        return sb.toString();
    }

    public static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() <= maxLen) {
            return singleLine;
        }
        if (maxLen <= 3) {
            return singleLine.substring(0, Math.max(0, maxLen));
        }
        return singleLine.substring(0, maxLen - 3) + "...";
    }

    public static String formatDuration(long durationMs) {
        if (durationMs < 0) {
            return "-";
        }
        if (durationMs < 1000L) {
            return durationMs + "ms";
        }
        if (durationMs < 60_000L) {
            return String.format("%.1fs", durationMs / 1000.0);
        }
        long totalSeconds = durationMs / 1000L;
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return String.format("%dm %ds", minutes, seconds);
    }

    public static String formatAge(long epochMs, long nowMs) {
        if (epochMs <= 0) {
            return "-";
        }
        long diffMs = Math.max(0L, nowMs - epochMs);
        return formatDuration(diffMs) + " ago";
    }

    private static void appendRow(StringBuilder sb, List<String> cells, int[] widths) {
        for (int c = 0; c < widths.length; c++) {
            if (c > 0) {
                sb.append(" | ");
            }
            String value = c < cells.size() ? safe(cells.get(c)) : "";
            sb.append(value);
            int pad = widths[c] - value.length();
            if (pad > 0) {
                sb.append(" ".repeat(pad));
            }
        }
        sb.append(System.lineSeparator());
    }

    private static void appendSeparator(StringBuilder sb, int[] widths) {
        for (int c = 0; c < widths.length; c++) {
            if (c > 0) {
                sb.append("-+-");
            }
            sb.append("-".repeat(widths[c]));
        }
        sb.append(System.lineSeparator());
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
