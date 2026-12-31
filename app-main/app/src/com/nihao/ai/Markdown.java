package com.nihao.ai;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

/**
 * 轻量 Markdown 渲染：粗体、行内代码、代码块、标题、列表、引用。
 * 流式上屏时每帧对全文重跑，文本量级下足够快。
 */
public final class Markdown {
    private Markdown() {}

    public static CharSequence render(String md) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = md.split("\n", -1);
        boolean inCode = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().startsWith("```")) {
                inCode = !inCode;
                continue;
            }
            if (i > 0 && out.length() > 0) out.append("\n");
            if (inCode) {
                int start = out.length();
                out.append(line.isEmpty() ? " " : line);
                out.setSpan(new TypefaceSpan("monospace"), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(0x141A1D21), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(0.92f), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.startsWith("### ")) {
                appendInline(out, trimmed.substring(4), true, 1.08f);
            } else if (trimmed.startsWith("## ")) {
                appendInline(out, trimmed.substring(3), true, 1.16f);
            } else if (trimmed.startsWith("# ")) {
                appendInline(out, trimmed.substring(2), true, 1.26f);
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                out.append("•  ");
                appendInline(out, trimmed.substring(2), false, 1f);
            } else if (isNumbered(trimmed)) {
                int dot = trimmed.indexOf('.');
                if (dot < 0) dot = trimmed.indexOf('、');
                out.append(trimmed.substring(0, dot + 1)).append("  ");
                appendInline(out, trimmed.substring(dot + 1).trim(), false, 1f);
            } else if (trimmed.startsWith("> ")) {
                out.append("▎ ");
                appendInline(out, trimmed.substring(2), false, 1f);
            } else {
                appendInline(out, line, false, 1f);
            }
        }
        return out;
    }

    private static boolean isNumbered(String s) {
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        return i > 0 && i + 1 < s.length()
                && (s.charAt(i) == '.' || s.charAt(i) == '、')
                && Character.isWhitespace(s.charAt(i + 1));
    }

    private static void appendInline(SpannableStringBuilder out, String s,
                                     boolean boldAll, float sizeScale) {
        int lineStart = out.length();
        int i = 0;
        while (i < s.length()) {
            if (s.startsWith("**", i)) {
                int end = s.indexOf("**", i + 2);
                if (end > i + 2) {
                    int start = out.length();
                    out.append(s, i + 2, end);
                    out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end + 2;
                    continue;
                }
            }
            if (s.charAt(i) == '`') {
                int end = s.indexOf('`', i + 1);
                if (end > i + 1) {
                    int start = out.length();
                    out.append(s, i + 1, end);
                    out.setSpan(new TypefaceSpan("monospace"), start, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new BackgroundColorSpan(0x141A1D21), start, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end + 1;
                    continue;
                }
            }
            int j = i + 1;
            while (j < s.length() && s.charAt(j) != '*' && s.charAt(j) != '`') j++;
            out.append(s, i, j);
            i = j;
        }
        if (boldAll && out.length() > lineStart) {
            out.setSpan(new StyleSpan(Typeface.BOLD), lineStart, out.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (sizeScale != 1f && out.length() > lineStart) {
            out.setSpan(new RelativeSizeSpan(sizeScale), lineStart, out.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
}
