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
        public static final int SCROLL = 1, BOTTOM = 4, TOP = 5, REVERSE = 6, SPECIAL = 7;
        public final int color;
        public final int mode;
        public final Motion motion;
        public Cue(long start, long end, String text, int color) {
            this(start,end,text,color,SCROLL);
        }
        public Cue(long start, long end, String text, int color, int mode) {
            this(start,end,text,color,mode,null);
        }
        public Cue(long start, long end, String text, int color, int mode, Motion motion) {
            this.motion = motion;
            this.start = start; this.end = end; this.text = text; this.color = color; this.mode = mode;
        }
    }
    /** Numeric mode 7 only. Never interpret commands, load fonts or execute scripts from a comment. */
    public static final class Motion {
        public final float startX, startY, endX, endY, fromAlpha, toAlpha, rotation;
        public final int delay, travel;
        public Motion(float startX, float startY, float endX, float endY, float fromAlpha, float toAlpha,
                      float rotation, int delay, int travel) {
            this.startX = unit(startX); this.startY = unit(startY);
            this.endX = unit(endX); this.endY = unit(endY);
            this.fromAlpha = unit(fromAlpha); this.toAlpha = unit(toAlpha);
            if (!Float.isFinite(rotation) || Math.abs(rotation)>360 || delay<0 || delay>15000 ||
                    travel<1 || travel>15000) throw new IllegalArgumentException();
            this.rotation = rotation; this.delay = delay; this.travel = travel;
        }
        private static float unit(float n) {
            if (!(n >= 0 && n <= 1)) throw new IllegalArgumentException();
            return n;
        }
        private static float coordinate(double value, int span) {
            return unit((float)(value > 1 ? value / span : value));
        }
        private static Motion parse(JSONArray a, int duration) {
            if (a.length()<7 || duration<200 || duration>15000) return null;
            try {
                float x = coordinate(a.optDouble(0), 682), y = coordinate(a.optDouble(1), 438);
                String[] alpha = a.optString(2).split("-", 2);
                float from = Float.parseFloat(alpha[0]);
                float to = alpha.length==1 ? from : Float.parseFloat(alpha[1]);
                int delay = Math.max(0, Math.min(duration, a.optInt(10,0)));
                int travel = Math.max(1, Math.min(duration, a.optInt(9,duration-delay)));
                return new Motion(x,y,a.isNull(7) ? x : coordinate(a.optDouble(7),682),
                        a.isNull(8) ? y : coordinate(a.optDouble(8),438),from,to,
                        (float)a.optDouble(5,0),delay,travel);
            } catch (IllegalArgumentException invalid) { return null; }
        }
        public float fraction(long elapsed) {
            return Math.min(1f, Math.max(0f, (elapsed-delay)/(float)travel));
        }
        public float alpha(long elapsed, long duration) {
            return fromAlpha + (toAlpha-fromAlpha)*Math.min(1f, Math.max(0f, elapsed/(float)duration));
        }
    }
    private static final Pattern TIME = Pattern.compile("(?:(\\d+):)?(\\d{1,3}):(\\d{1,2})(?:[.,:](\\d{1,3}))?");
    private static final Pattern TAG = Pattern.compile("<[^>]+>|\\{[^}]+\\}");
    private static final Pattern DANMAKU = Pattern.compile("(?s)<d\\s+[^>]*p=[\"']([.0-9]+),([^,]*),[^,]*,([0-9]+)[^\"']*[\"'][^>]*>(.*?)</d>");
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

    private static String[] words(String input) {
        String normalized = input.toLowerCase(Locale.ROOT).trim();
        if (normalized.isEmpty()) return new String[0];
        return normalized.split(normalized.contains("\n") || normalized.contains("\r") ? "[\\r\\n]+" : "[\\s,，、]+");
    }

    private static boolean allowed(String value, String[] words, List<Pattern> filters) {
        if (value.isEmpty()) return false;
        if (words.length > 0) {
            String lower = value.toLowerCase(Locale.ROOT);
            for (String word : words) if (!word.trim().isEmpty() && lower.contains(word.trim())) return false;
        }
        for (Pattern filter : filters) if (filter.matcher(value).find()) return false;
        return true;
    }

    public static List<Cue> filtered(List<Cue> input, String blocked, String expressions) {
        List<Pattern> rules = rules(expressions);
        String[] words = words(blocked);
        ArrayList<Cue> result = new ArrayList<>();
        for (Cue cue : input) {
            if (result.size() == 50000) break;
            if (cue.start >= 0 && cue.start <= 86400000 && cue.text.length() <= 512 &&
                    allowed(cue.text, words, rules)) result.add(cue);
        }
        result.sort(Comparator.comparingLong(c -> c.start));
        return result;
    }

    public static List<Cue> comments(String raw, String blocked, String expressions) throws org.json.JSONException {
        List<Pattern> rules = rules(expressions);
        String[] words = words(blocked);
        ArrayList<Cue> result = new ArrayList<>();
        String input = raw.startsWith("\uFEFF") ? raw.substring(1).trim() : raw.trim();
        if (input.startsWith("<")) {
            Matcher m = DANMAKU.matcher(input);
            while (m.find() && result.size() < 50000) {
                try { add(result, Double.parseDouble(m.group(1)), m.group(2), m.group(3), m.group(4), words, rules); }
                catch (NumberFormatException ignored) { /* Skip only the malformed cue. */ }
            }
        } else {
            JSONArray list;
            if (input.startsWith("[")) list = new JSONArray(input);
            else {
                JSONObject root = new JSONObject(input);
                list = root.optJSONArray("comments");
                if (list == null) list = root.getJSONArray("data");
            }
            for (int i = 0; i < Math.min(list.length(), 50000); i++) {
                JSONArray row = list.optJSONArray(i);
                if (row != null && row.length() >= 5) {
                    add(result,row.optDouble(0,-1),row.optString(1),row.optString(2),row.optString(4),words,rules);
                    continue;
                }
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                String[] p = o.optString("p").split(",",9);
                try {
                    double seconds = o.has("time") ? o.optDouble("time",-1) : Double.parseDouble(p[0]);
                    String mode = o.optString("mode", o.optString("type", p.length >= 2 ? p[1] : ""));
                    // Dandan stores color at 2. Bilibili includes font size first.
                    String color = o.optString("color",p.length >= 5 ? p[3] : p.length >= 3 ? p[2] : "");
                    add(result, seconds, mode, color, o.optString("text",o.optString("m",o.optString("content"))), words, rules);
                } catch (NumberFormatException ignored) { /* Keep later rows. */ }
            }
        }
        result.sort(Comparator.comparingLong(c -> c.start));
        return result;
    }

    private static void add(List<Cue> result, double seconds, String mode, String rgb, String raw,
                            String[] words, List<Pattern> filters) {
        if (!Double.isFinite(seconds) || seconds < 0 || seconds > 86400 || raw.length()>4096) return;
        int type;
        int life = 8000;
        Motion motion = null;
        switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "4": case "bottom": type = Cue.BOTTOM; break;
            case "5": case "top": type = Cue.TOP; break;
            case "6": case "reverse": type = Cue.REVERSE; break;
            case "7":
                try {
                    if (raw.chars().filter(c -> c=='[' || c=='{').limit(16).count()>=16) return;
                    JSONArray a = new JSONArray(raw.replace("&quot;", "\""));
                    Object label = a.opt(4);
                    if (!(label instanceof String)) return;
                    raw = (String)label;
                    int duration = Math.round((float)a.optDouble(3,0)*1000);
                    motion = Motion.parse(a,duration);
                    if (motion != null) life = duration;
                } catch (org.json.JSONException invalid) { return; }
                type = motion == null ? Cue.TOP : Cue.SPECIAL;
                break;
            case "8": case "9": case "code": case "bas": return;
            default: type = Cue.SCROLL;
        }
        if (raw.length() > 512 || raw.startsWith("[0,") || raw.startsWith("def text ")) return;
        String value = text(raw).replace("&quot;", "\"").replace("&apos;", "'")
                .replace('\r',' ').replace('\n',' ').replace('\t',' ').trim();
        if (!allowed(value, words, filters)) return;
        int color;
        try {
            color = rgb.startsWith("#") ? Integer.parseInt(rgb.substring(1),16) :
                    rgb.startsWith("0x") ? Integer.parseInt(rgb.substring(2),16) : (int)Long.parseLong(rgb);
        } catch (NumberFormatException invalid) { color = 0xffffff; }
        long start = Math.round(seconds * 1000);
        result.add(new Cue(start, start+life, value, color | 0xff000000, type, motion));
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
