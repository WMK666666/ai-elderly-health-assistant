package com.example.backend.service.ai;

import com.example.backend.common.util.ChineseNumberParser;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从老人的话里抽「记血压 / 记血糖」要用的字段：是哪一种、数值多少、饭前还是饭后。
 *
 * <p>与 {@link DrugBoxSlotParser} 同一层定位：只做"从一句话里切出字段"，
 * 不做判定、不查库、不拼话术（判定归 {@code VitalThresholds}，话术归 {@code VitalAnalysisService}）。
 *
 * <p><b>⚠️ 这一类解析最大的坑：别把「一下」当成数字。</b>
 * 老人说「帮我<b>记一下</b>血压」——里面有个「一」。无条件抽数字的话，
 * 这句会被读成「高压 = 1」，于是血压 150 记成 1，而且<b>一路不报错</b>：
 * 数值看着是个合法整数，流程照常走完，只是老人和医生从此看到一份假数据。
 * 所以这里的取数规则是<b>先按标签锚定</b>（「高压…」「低压…」「血糖…」），
 * 只有在"去掉标签和语气词之后，整句话就剩一个数"时才认那个裸数。
 *
 * <p>数值一律交给 {@link ChineseNumberParser}（全项目唯一一份中文数字解析），
 * 并且<b>三位数走 {@code parseWithHundreds}</b>：{@code parse("一百五")} 只支持到 99、
 * 会退回首字得到 1，血压动辄「一百五」，用错方法就是把 150 记成 1。
 *
 * <p><b>⚠️ 第二个坑：ASR 的标点。</b>老人答「150」，链路里拿到的是「150<b>。</b>」。
 * 所有"整句就剩一个数"的判据都是整串匹配，一个句号就让它全部落空——
 * 数值说对了却回他一句「我没听清」。所以取数之前先 {@link #normalize} 削标点。
 */
public final class VitalSlotParser {

    private VitalSlotParser() {
    }

    /** 血压 / 血糖 在库里的代码（与 {@code VitalRecord.SignType} 一致） */
    public static final String BLOOD_PRESSURE = "blood_pressure";
    public static final String BLOOD_SUGAR = "blood_sugar";

    /** 数字里"是/大概/约"这类垫字，可有可无 */
    private static final String OPT = "(?:是|为|大概|约|有|在|到)?\\s*";

    /** 血压那样的一串数字：阿拉伯「150」或中文「一百五」 */
    private static final String NUM = "([0-9]{2,3}|[零〇一二两三四五六七八九十百]{1,5})";

    private static final Pattern SYSTOLIC =
            Pattern.compile("(?:高压|收缩压|上压)" + OPT + NUM);
    private static final Pattern DIASTOLIC =
            Pattern.compile("(?:低压|舒张压|下压)" + OPT + NUM);
    private static final Pattern PULSE =
            Pattern.compile("(?:脉搏|心率)" + OPT + NUM);
    private static final Pattern GLUCOSE = Pattern.compile(
            "(?:血糖)" + OPT + "([0-9]+(?:\\.[0-9]+)?"
                    + "|[零〇一二两三四五六七八九十百]{1,3}(?:点[零〇一二两三四五六七八九十百]{1,2})?)");

    /** 「150/95」这种连着报两个数的说法 */
    private static final Pattern BP_PAIR =
            Pattern.compile("([0-9]{2,3})\\s*[/／]\\s*([0-9]{2,3})");

    private static final Pattern FASTING =
            Pattern.compile("(空腹|饭前|没吃饭|没吃早饭|早上没吃|餐前)");
    private static final Pattern AFTER_MEAL =
            Pattern.compile("(饭后|吃完饭|餐后|吃过饭|吃完早饭|吃完午饭|吃完晚饭)");
    private static final Pattern BEFORE_BED = Pattern.compile("(睡前|睡觉前|临睡)");

    /**
     * 语气词与标签词：判"整句是不是就剩一个数"之前先削掉。
     * ⚠️「一下」「一点」必须削 —— 它们是「记一下」「一点」这类口语垫字，不是数值。
     */
    private static final Pattern NOISE = Pattern.compile(
            "(高压|低压|血糖|脉搏|收缩压|舒张压|血压|是|为|的|了|呀|啊|嗯|哦|大概|差不多|左右|约"
                    + "|一下|一点|一下儿|那个|就|吧|我|测|量|记|到|有|说的是|等于)");

    private static final Pattern BARE_INT =
            Pattern.compile("^[零〇一二两三四五六七八九十百]{1,5}$|^[0-9]{2,3}$");
    private static final Pattern BARE_DECIMAL =
            Pattern.compile("^[0-9]+(\\.[0-9]+)?$"
                    + "|^[零〇一二两三四五六七八九十百]{1,3}点[零〇一二两三四五六七八九十百]{1,2}$");

    /**
     * 只留"值本身"用的字符（汉字、数字、字母，以及血糖的小数点、血压的斜杠），
     * 其余（标点、空白、语气符号）一概削掉。
     */
    private static final Pattern NON_VALUE = Pattern.compile("[^\\u4e00-\\u9fa5a-zA-Z0-9./／]");

    /** 一句话抽出来的全部字段 */
    public static final class Slots {

        private final String signType;
        private final Integer systolic;
        private final Integer diastolic;
        private final Integer pulse;
        private final BigDecimal glucose;
        private final String timing;
        /** 整句就剩一个整数（且没能锚到具体字段）时放在这里，由追问流程按"刚问的是哪一项"归位 */
        private final Integer bareInt;
        /** 同上，但是小数（血糖用） */
        private final BigDecimal bareDecimal;

        private Slots(String signType, Integer systolic, Integer diastolic, Integer pulse,
                      BigDecimal glucose, String timing, Integer bareInt, BigDecimal bareDecimal) {
            this.signType = signType;
            this.systolic = systolic;
            this.diastolic = diastolic;
            this.pulse = pulse;
            this.glucose = glucose;
            this.timing = timing;
            this.bareInt = bareInt;
            this.bareDecimal = bareDecimal;
        }

        public static Slots empty() {
            return new Slots(null, null, null, null, null, null, null, null);
        }

        public boolean hasAnything() {
            return signType != null || systolic != null || diastolic != null || pulse != null
                    || glucose != null || timing != null || bareInt != null || bareDecimal != null;
        }

        public String signType() {
            return signType;
        }

        public Integer systolic() {
            return systolic;
        }

        public Integer diastolic() {
            return diastolic;
        }

        public Integer pulse() {
            return pulse;
        }

        public BigDecimal glucose() {
            return glucose;
        }

        public String timing() {
            return timing;
        }

        public Integer bareInt() {
            return bareInt;
        }

        public BigDecimal bareDecimal() {
            return bareDecimal;
        }
    }

    /** 抽一句话里的全部字段（规则层与补答共用） */
    public static Slots parse(String text) {
        if (text == null || text.isBlank()) {
            return Slots.empty();
        }
        String t = normalize(text);
        if (t.isEmpty()) {
            return Slots.empty();
        }

        Integer sys = anchoredInt(SYSTOLIC, t);
        Integer dia = anchoredInt(DIASTOLIC, t);
        Integer pulse = anchoredInt(PULSE, t);
        BigDecimal glu = anchoredDecimal(GLUCOSE, t);

        if (sys == null || dia == null) {
            Matcher pair = BP_PAIR.matcher(t);
            if (pair.find()) {
                if (sys == null) {
                    sys = Integer.valueOf(pair.group(1));
                }
                if (dia == null) {
                    dia = Integer.valueOf(pair.group(2));
                }
            }
        }

        Integer bareInt = null;
        BigDecimal bareDecimal = null;
        if (sys == null && dia == null && glu == null && pulse == null) {
            String stripped = NOISE.matcher(t).replaceAll("").trim();
            if (BARE_INT.matcher(stripped).matches()) {
                Integer value = ChineseNumberParser.parseWithHundreds(stripped);
                if (value != null && value >= 20) {
                    bareInt = value;
                }
            } else if (BARE_DECIMAL.matcher(stripped).matches()) {
                bareDecimal = ChineseNumberParser.parseDecimal(stripped);
            }
        }

        return new Slots(signTypeOf(t), sys, dia, pulse, glu, timingOf(t), bareInt, bareDecimal);
    }

    /** 他这句话里提的是血压还是血糖；两个都提到（或都没提）就返回 null，不替他猜 */
    public static String signTypeOf(String text) {
        if (text == null) {
            return null;
        }
        String t = normalize(text);
        boolean bp = t.contains("血压") || t.contains("高压") || t.contains("低压");
        boolean sugar = t.contains("血糖");
        if (bp && sugar) {
            return null;
        }
        if (bp) {
            return BLOOD_PRESSURE;
        }
        return sugar ? BLOOD_SUGAR : null;
    }

    public static String timingOf(String text) {
        if (text == null) {
            return null;
        }
        String t = normalize(text);
        if (FASTING.matcher(t).find()) {
            return "fasting";
        }
        if (AFTER_MEAL.matcher(t).find()) {
            return "after_meal";
        }
        if (BEFORE_BED.matcher(t).find()) {
            return "before_bed";
        }
        return null;
    }

    /**
     * 归一他说的那句话：削掉标点与空白，只留值本身要用的字符。
     *
     * <p><b>为什么非削不可（2026-09-27 线上实测）：</b>ASR 会自动加句读 ——
     * 老人对着屏幕答「150」，系统收到的原话是「150<b>。</b>」。
     * 而"整句是不是就剩一个数"这条判据是<b>整串匹配</b>（{@link #BARE_INT}），
     * 多一个句号就整条落空：他数值说得一字不差，系统却回他「我没听清，您再说一遍」，
     * 追问链原地打转，怎么答都记不下来。
     *
     * <p>同一个句号还会打穿<b>标签锚定</b>：{@code "高压，150。"} 里标签与数字之间夹了逗号，
     * {@code OPT} 那一段只认"是/为/大概"这类垫字，一样抽不出 150。
     *
     * <p>削完再把<b>首尾</b>的 {@code .} {@code /} 修掉（{@code "150."} → {@code "150"}），
     * 但<b>中段必须留</b>：{@code "7.2"} 的点与 {@code "150/95"} 的斜杠都是值本身，削了就把数读错。
     */
    private static String normalize(String text) {
        String kept = NON_VALUE.matcher(text).replaceAll("");
        int from = 0;
        int to = kept.length();
        while (from < to && isSeparator(kept.charAt(from))) {
            from++;
        }
        while (to > from && isSeparator(kept.charAt(to - 1))) {
            to--;
        }
        return kept.substring(from, to);
    }

    private static boolean isSeparator(char ch) {
        return ch == '.' || ch == '/' || ch == '／';
    }

    /** 一句话里有没有"能当测量值"的东西（用来判断他是不是在回答追问） */
    public static boolean hasMeasurement(String text) {
        Slots slots = parse(text);
        return slots.systolic != null || slots.diastolic != null || slots.glucose != null
                || slots.bareInt != null || slots.bareDecimal != null;
    }

    private static Integer anchoredInt(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            return null;
        }
        return ChineseNumberParser.parseWithHundreds(m.group(1));
    }

    private static BigDecimal anchoredDecimal(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            return null;
        }
        return ChineseNumberParser.parseDecimal(m.group(1));
    }
}
