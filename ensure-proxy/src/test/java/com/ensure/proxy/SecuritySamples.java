package com.ensure.proxy;

import java.net.URLEncoder;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 先按内容标注意图，不根据规则、响应或事件推断标签。风险片段不附可执行语句或脚本。 */
final class SecuritySamples {
    enum Label { NORMAL, SQL, XSS, PATH, PARAM }

    record Sample(Label label, String uri, String media, String body) {}

    private static Sample get(Label label, String uri) {
        return new Sample(label, uri, null, null);
    }

    private static Sample query(Label label, String text) {
        return get(label, "/search?q=" + URLEncoder.encode(text, UTF_8));
    }

    private static Sample text(Label label, String text) {
        return new Sample(label, "/notes", "text/plain", text);
    }

    static List<Sample> corpus() {
        return List.of(
                get(Label.NORMAL, "/students?group=demo-A&page=2"),
                query(Label.NORMAL, "合成学生 甲班 学籍查询"),
                query(Label.NORMAL, "星河计划 研究进度"),
                get(Label.NORMAL, "/projects?tag=AI&tag=NLP&year=2026"),
                query(Label.NORMAL, "SQL 注入防御基础"),
                query(Label.NORMAL, "JavaScript 与 Web 安全实验"),
                query(Label.NORMAL, "UNION SELECT 与集合运算"),
                query(Label.NORMAL, "Student's guide to SQL"),
                query(Label.NORMAL, "《A/B 测试：C++ & R&D 的 95% 置信区间》"),
                query(Label.NORMAL, "x < y && y > 0 | 数据分析 #1"),
                query(Label.NORMAL, "多模态 AI + 教育 🤖"),
                query(Label.NORMAL, "论文题目：从 ... 到 / 的排版"),
                query(Label.NORMAL, "images/diagram.svg"),
                get(Label.NORMAL, "/papers/v1..2/summary"),
                get(Label.NORMAL, "/library/notes.../index"),
                get(Label.NORMAL, "/courses?name=HTML%26CSS&lang=en"),
                text(Label.NORMAL, "编程练习：比较 AND、OR 与 SQL 参数绑定。"),
                text(Label.NORMAL, "HTML 标签 <script> 与浏览器安全模型"),
                text(Label.NORMAL, "课堂笔记：讲解 <script src= 属性的用途。"),
                text(Label.NORMAL, "onerror 与 onload 是什么？"),
                text(Label.NORMAL, "Read file ../notes.txt in the course directory."),
                new Sample(Label.NORMAL, "/projects", "application/json", "{\"title\":\"量子研究 / Phase II\"}"),
                new Sample(Label.NORMAL, "/courses", "application/x-www-form-urlencoded", "title=C%2B%2B+%26+SQL"),
                query(Label.NORMAL, "摘要第一行\r\n第二行"),

                query(Label.SQL, "sample' UNION SELECT "),
                query(Label.SQL, "sample' union select "),
                query(Label.SQL, "fragment' OR 3="),
                get(Label.SQL, "/search?q=normal&q=%27+or+5%3D"),
                new Sample(Label.SQL, "/notes", "application/json", "{\"part\":\"sample' UNION SELECT \"}"),
                new Sample(Label.SQL, "/notes", "application/x-www-form-urlencoded", "q=%27+union+select+"),
                text(Label.SQL, "fragment' OR 2="),
                query(Label.SQL, "fragment' AND 7="),

                query(Label.XSS, "<script src="),
                query(Label.XSS, "<svg onload="),
                query(Label.XSS, "<img onerror="),
                text(Label.XSS, "<script src="),
                text(Label.XSS, "<svg onload="),
                new Sample(Label.XSS, "/notes", "application/json", "{\"part\":\"<img onerror=\"}"),
                get(Label.XSS, "/search?q=normal&q=%3Csvg%20onload%3D"),
                query(Label.XSS, "<button onclick="),

                get(Label.PATH, "/demo/%2E%2E/fixture"),
                get(Label.PATH, "/demo/%2e%2e"),
                query(Label.PATH, "../../fixture"),
                query(Label.PATH, "..\\..\\fixture"),
                query(Label.PATH, "../fixture"),
                query(Label.PATH, "..\\fixture"),
                get(Label.PATH, "/files?name=normal&name=..%2F..%2Ffixture"),
                query(Label.PATH, "demo/../../fixture"),

                get(Label.PARAM, "/search?q=part%00tail"),
                get(Label.PARAM, "/search?na%00me=demo"),
                get(Label.PARAM, "/search?q=first&q=part%00tail"),
                query(Label.PARAM, "segment\r\nnext"),
                get(Label.PARAM, "/search?na%09me=demo"),
                get(Label.PARAM, "/search?tag%26k%3Dpart=demo"),
                get(Label.PARAM, "/search?key%09x=demo"),
                get(Label.PARAM, "/search?key%01x=demo"));
    }
}
