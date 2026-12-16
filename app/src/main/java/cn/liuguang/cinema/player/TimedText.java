package cn.liuguang.cinema.player;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** All time units are milliseconds on the media clock, independent of the display refresh rate. */
public final class TimedText {
    public static final class Cue {
        public final long start;
        public final long end;
        public final String text;
        public final int color;
        public Cue(long start, long end, String text, int color) {
            this.start = start; this.end = end; this.text = text; this.color = color;
        }
    }
    private static final Pattern TIME = Pattern.compile("(?:(\\d+):)?(\\d{1,3}):(\\d{1,2})(?:[.,:](\\d{1,3}))?");
    private static final Pattern TAG = Pattern.compile("<[^>]+>|\\{[^}]+\\}");
    private static final Pattern DANMAKU = Pattern.compile("(?s)<d\\s+[^>]*p=[\"']([.0-9]+),[^,]*,[^,]*,([0-9]+)[^\"']*[\"'][^>]*>(.*?)</d>");
    private static final Pattern LRC = Pattern.compile("\\[(\\d+):(\\d+)(?:[.:](\\d+))?\\]");
    private TimedText() {}

    private static long parse(String text) {
        Matcher m = TIME.matcher(text);
        if (!m.find()) return -1;
        return timestamp(m.group(1), m.group(2), m.group(3), m.group(4));
    }
    private static long timestamp(String hour, String minutes, String seconds, String fraction) {
        try {
            String ms = (fraction == null ? "" : fraction) + "000";
            return (hour == null ? 0L : Long.parseLong(hour) * 3600000L) +
                Long.parseLong(minutes) * 60000L + Long.parseLong(seconds) * 1000L + Long.parseLong(ms.substring(0, 3));
        } catch (NumberFormatException error) { return -1; }
    }
    private static String text(String raw) {
        return TAG.matcher(raw).replaceAll("").replace("\\N", "\n").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&amp;", "&").trim();
    }

    public static List<Cue> captions(String input) {
        ArrayList<Cue> rows = new ArrayList<>();
        String[] lines = input.replace("\r", "").split("\n");
        for (int i = 0; i < lines.length && rows.size() < 30000; i++) {
            String line = lines[i].trim();
            if (line.contains("-->")) {
                String[] times = line.split("-->", 2);
                long start = parse(times[0]), end = parse(times[1]);
                StringBuilder body = new StringBuilder();
                while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty() && !lines[i + 1].contains("-->")) {
                    if (body.length() > 0) body.append('\n');
                    body.append(lines[++i]);
                }
                if (start >= 0 && end > start) rows.add(new Cue(start, end, text(body.toString()), -1));
            } else if (line.startsWith("Dialogue:")) {
                String[] parts = line.split(",", 10);
                if (parts.length < 10) continue;
                long start = parse(parts[1]), end = parse(parts[2]);
                if (start >= 0 && end > start) rows.add(new Cue(start, end, text(parts[9]), -1));
            } else {
                Matcher lrc = LRC.matcher(line);
                String value = text(LRC.matcher(line).replaceAll(""));
                while (lrc.find() && !value.isEmpty()) {
                    long start = timestamp(null, lrc.group(1), lrc.group(2), lrc.group(3));
                    if (start >= 0) rows.add(new Cue(start, Long.MAX_VALUE, value, -1));
                }
            }
        }
        rows.sort(Comparator.comparingLong(c -> c.start));
        return rows;
    }

    private static List<Pattern> rules(String expressions) {
        List<Pattern> rules = new ArrayList<>();
        for (String line : expressions.split("\n")) {
            if (!line.trim().isEmpty() && rules.size() < 64) rules.add(Pattern.compile(line.trim()));
        }
        return rules;
    }

    public static List<Cue> filtered(List<Cue> input, String blocked, String expressions) {
        List<Pattern> rules = rules(expressions);
        String[] words = blocked.toLowerCase(Locale.ROOT).split("[,，\\n]");
        ArrayList<Cue> result = new ArrayList<>();
        for (Cue cue : input) {
            if (result.size() == 50000) break;
            add(result, cue.start / 1000.0, cue.color, cue.text, words, rules);
        }
        result.sort(Comparator.comparingLong(c -> c.start));
        return result;
    }

    public static List<Cue> comments(String raw, String blocked, String expressions) throws org.json.JSONException {
        List<Pattern> rules = rules(expressions);
        String[] words = blocked.toLowerCase(Locale.ROOT).split("[,，\\n]");
        ArrayList<Cue> result = new ArrayList<>();
        if (raw.trim().startsWith("<")) {
            Matcher m = DANMAKU.matcher(raw);
            while (m.find() && result.size() < 50000) {
                try { add(result, Double.parseDouble(m.group(1)), Integer.parseInt(m.group(2)), m.group(3), words, rules); }
                catch (NumberFormatException ignored) { /* Skip only the malformed cue. */ }
            }
        } else {
            JSONArray list = raw.trim().startsWith("[") ? new JSONArray(raw) : new JSONObject(raw).getJSONArray("comments");
            for (int i = 0; i < Math.min(list.length(), 50000); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                String[] p = o.optString("p").split(",");
                try {
                    double seconds = p.length >= 3 ? Double.parseDouble(p[0]) : o.optDouble("time", -1);
                    int color = p.length >= 3 ? Integer.parseInt(p[2]) : o.optInt("color", 0xffffff);
                    add(result, seconds, color, o.optString("m", o.optString("text")), words, rules);
                } catch (NumberFormatException ignored) { /* Keep later rows. */ }
            }
        }
        result.sort(Comparator.comparingLong(c -> c.start));
        return result;
    }
    private static void add(List<Cue> result, double seconds, int color, String raw, String[] words, List<Pattern> filters) {
        if (!Double.isFinite(seconds) || seconds < 0 || seconds > 86400 || raw.length() > 512) return;
        String value = text(raw);
        if (value.isEmpty()) return;
        String lower = value.toLowerCase(Locale.ROOT);
        for (String word : words) if (!word.trim().isEmpty() && lower.contains(word.trim())) return;
        for (Pattern filter : filters) if (filter.matcher(value).find()) return;
        long start = Math.round(seconds * 1000);
        result.add(new Cue(start, start + 8000, value, color | 0xff000000));
    }

    public static int indexAt(List<Cue> items, long clock) {
        int low = 0, high = items.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (items.get(mid).start <= clock) low = mid + 1;
            else high = mid;
        }
        return low - 1;
    }
    public static String active(List<Cue> items, long clock) {
        int index = indexAt(items, clock);
        return index >= 0 && clock < items.get(index).end ? items.get(index).text : "";
    }
}
