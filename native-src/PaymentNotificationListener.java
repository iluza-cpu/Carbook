package com.mycarbook.app;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PaymentNotificationListener extends NotificationListenerService {
    public static final String PREFS_NAME = "MyCarbookNotifs";
    public static final String KEY_PAYMENTS = "recent_payments";

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName()) || pkg.equals("android") || pkg.equals("com.android.systemui")) {
            return;
        }

        Bundle extras = sbn.getNotification().extras;
        if (extras == null) return;

        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);

        String title = titleCs != null ? titleCs.toString().trim() : "";
        String body = (bigCs != null && bigCs.length() > 0)
                ? bigCs.toString().trim()
                : (textCs != null ? textCs.toString().trim() : "");

        String fullText = (title + "\n" + body).trim();
        if (fullText.isEmpty()) return;

        // Skip cancellation notifications (e.g., self-service gas pre-auth cancel)
        if (fullText.contains("취소")) return;

        // Require at least one payment/approval/fuel keyword
        if (!(fullText.contains("승인") || fullText.contains("결제") || fullText.contains("일시불")
                || fullText.contains("할부") || fullText.contains("주유") || fullText.contains("출금")
                || fullText.contains("적립"))) {
            return;
        }

        long amount = extractAmount(fullText);
        if (amount < 1000 || amount > 10000000) return;

        String merchant = extractMerchant(title, body);
        savePayment(amount, merchant, pkg, fullText);
    }

    private long extractAmount(String text) {
        // Priority 1: amount immediately followed by 원 + 일시불/할부/승인/결제
        Pattern p1 = Pattern.compile("([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{4,8})\\s*원(?=\\s*(?:일시불|할부|결제|승인))");
        Matcher m1 = p1.matcher(text);
        if (m1.find()) {
            return parseLongSafe(m1.group(1));
        }

        // Priority 2: any amount + 원 NOT preceded by 누적/잔액/한도/포인트
        Pattern p2 = Pattern.compile("([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{4,8})\\s*원");
        Matcher m2 = p2.matcher(text);
        while (m2.find()) {
            int start = Math.max(0, m2.start() - 6);
            String prefix = text.substring(start, m2.start());
            if (prefix.contains("누적") || prefix.contains("잔액") || prefix.contains("한도") || prefix.contains("포인트")) {
                continue;
            }
            long v = parseLongSafe(m2.group(1));
            if (v >= 1000) return v;
        }
        return 0;
    }

    private long parseLongSafe(String s) {
        try {
            return Long.parseLong(s.replace(",", "").trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private String extractMerchant(String title, String body) {
        String full = ((title == null ? "" : title) + "\n" + (body == null ? "" : body)).trim();
        String[] lines = full.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() < 2) continue;
            String cleaned = cleanMerchant(line);
            if (cleaned.length() < 2) continue;
            boolean hasLetter = false;
            for (int i = 0; i < cleaned.length(); i++) {
                if (Character.isLetter(cleaned.charAt(i))) {
                    hasLetter = true;
                    break;
                }
            }
            if (!hasLetter) continue;
            return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
        }
        return "카드 결제";
    }

    private String cleanMerchant(String text) {
        if (text == null) return "";
        String s = text;
        s = s.replaceAll("\\[[^\\]]*\\]", " ");
        s = s.replaceAll("(?:삼성|KB국민|신한|현대|롯데|우리|하나|NH농협|BC|씨티)\\s*[0-9]{0,4}\\s*(?:체크)?\\s*승인", " ");
        s = s.replaceAll("(KB국민카드|신한카드|삼성카드|현대카드|롯데카드|우리카드|하나카드|NH농협카드|농협카드|BC카드|씨티카드|카카오뱅크|토스뱅크|케이뱅크|IBK기업은행|기업은행|우체국|수협)", " ");
        s = s.replaceAll("(일시불|할부|승인|결제|체크|취소|거절|누적|포인트|잔액|한도|사용내역|승인내역|결제내역|알림|Web발신|web발신)", " ");
        s = s.replaceAll("[0-9][0-9,]*\\s*원", " ");
        s = s.replaceAll("\\d{1,2}[/.]\\d{1,2}\\s*\\d{1,2}:\\d{2}(?::\\d{2})?", " ");
        s = s.replaceAll("\\d{1,2}:\\d{2}(?::\\d{2})?", " ");
        s = s.replaceAll("[가-힣A-Za-z]\\*+[가-힣A-Za-z]?", " ");
        s = s.replaceAll("(^|[^0-9])[0-9]{4}(?![0-9])", "$1 ");
        s = s.replaceAll("\\s+", " ").trim();
        s = s.replaceAll("^[\\-:·,]+|[\\-:·,]+$", "").trim();
        return s;
    }


    private void savePayment(long amount, String merchant, String pkg, String raw) {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String existing = prefs.getString(KEY_PAYMENTS, "[]");
            JSONArray arr = new JSONArray(existing);
            long now = System.currentTimeMillis();

            if (arr.length() > 0) {
                JSONObject first = arr.getJSONObject(0);
                if (first.optLong("amount") == amount
                        && first.optString("merchant").equals(merchant)
                        && Math.abs(now - first.optLong("ts")) < 60000) {
                    return;
                }
            }

            SimpleDateFormat dfDate = new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA);
            SimpleDateFormat dfTime = new SimpleDateFormat("HH:mm", Locale.KOREA);
            Date d = new Date(now);

            JSONObject item = new JSONObject();
            item.put("id", "n_" + now);
            item.put("amount", amount);
            item.put("merchant", merchant);
            item.put("date", dfDate.format(d));
            item.put("time", dfTime.format(d));
            item.put("pkg", pkg);
            item.put("ts", now);
            item.put("raw", raw == null ? "" : raw);

            JSONArray next = new JSONArray();
            next.put(item);
            for (int i = 0; i < Math.min(arr.length(), 9); i++) {
                next.put(arr.getJSONObject(i));
            }
            prefs.edit().putString(KEY_PAYMENTS, next.toString()).apply();
        } catch (Exception ignored) {
        }
    }
}
