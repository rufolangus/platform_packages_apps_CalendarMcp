/*
 * Copyright (C) 2024 The AAOSP Project
 * Licensed under the Apache License, Version 2.0
 */
package com.android.calendar.mcp;

import android.Manifest;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.llm.IMcpToolProvider;
import android.net.Uri;
import android.os.IBinder;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Calendar MCP provider — reference second-MCP app for AAOSP. Wraps the
 * system CalendarProvider so the on-device LLM can list, find-free-time
 * in, and create events via tool calls.
 *
 * <p>Chains naturally with ContactsMcp for requests like "schedule
 * dinner with Sarah Chen Tuesday 7pm" — the model calls
 * {@code search_contacts} first, then {@code create_event}.
 *
 * <p>Follows the same two-layer consent contract as ContactsMcp:
 * {@code create_event} is marked {@code mcpRequiresConfirmation="true"}
 * so every call prompts the user via the launcher's HITL card; if the
 * service lacks {@code WRITE_CALENDAR} it launches
 * {@link PermissionRequestActivity} to request it in-app, falling
 * through to the launcher's "Open settings" CTA if BAL blocks.
 */
public class CalendarMcpService extends Service {

    private static final String TAG = "CalendarMcp";

    private final IMcpToolProvider.Stub mBinder = new IMcpToolProvider.Stub() {

        @Override
        public String invokeTool(String toolName, String argumentsJson) {
            Log.i(TAG, "invokeTool: " + toolName + " args=" + argumentsJson);
            try {
                JSONObject args = new JSONObject(
                        argumentsJson != null ? argumentsJson : "{}");
                switch (toolName) {
                    case "list_events":
                        return listEvents(args.optString("range", "today"));
                    case "find_free_time":
                        int dur = args.optInt("duration_minutes", 30);
                        return findFreeTime(dur);
                    case "create_event":
                        return createEvent(
                                args.optString("title", ""),
                                args.optString("start", ""),
                                args.optString("end", ""),
                                args.optString("description", ""));
                    default:
                        return error("Unknown tool: " + toolName);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error in " + toolName, e);
                return error(e.getMessage());
            }
        }

        @Override
        public String readResource(String resourceName) {
            return error("No resources exposed");
        }

        @Override
        public String listResources(String uriPattern) {
            return "[]";
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    // ------------------------------------------------------------------
    // Read tools
    // ------------------------------------------------------------------

    private String listEvents(String range) {
        if (!hasReadCalendar()) {
            return needsPermissionError(Manifest.permission.READ_CALENDAR);
        }
        long[] window = windowFor(range);
        long startMs = window[0], endMs = window[1];

        Uri uri = Events.CONTENT_URI;
        String[] proj = new String[]{
                Events._ID,
                Events.TITLE,
                Events.DTSTART,
                Events.DTEND,
                Events.ALL_DAY,
                Events.EVENT_LOCATION,
        };
        String sel = Events.DTSTART + " >= ? AND " + Events.DTSTART + " < ? AND "
                + Events.DELETED + " = 0";
        String[] selArgs = {String.valueOf(startMs), String.valueOf(endMs)};

        JSONArray out = new JSONArray();
        try (Cursor c = getContentResolver().query(uri, proj, sel, selArgs,
                Events.DTSTART + " ASC")) {
            if (c == null) return error("Failed to query events");
            int count = 0;
            while (c.moveToNext() && count < 50) {
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("id", c.getLong(0));
                    ev.put("title", nullSafe(c.getString(1)));
                    ev.put("start", formatIso(c.getLong(2)));
                    long end = c.isNull(3) ? c.getLong(2) + 3600_000L : c.getLong(3);
                    ev.put("end", formatIso(end));
                    ev.put("all_day", c.getInt(4) == 1);
                    String loc = c.getString(5);
                    if (loc != null && !loc.isEmpty()) ev.put("location", loc);
                    out.put(ev);
                    count++;
                } catch (JSONException ignored) {}
            }
        } catch (SecurityException se) {
            return needsPermissionError(Manifest.permission.READ_CALENDAR);
        }

        try {
            JSONObject result = new JSONObject();
            result.put("range", range);
            result.put("events", out);
            result.put("count", out.length());
            return result.toString();
        } catch (JSONException e) {
            return error("JSON error");
        }
    }

    private String findFreeTime(int durationMinutes) {
        if (durationMinutes <= 0) durationMinutes = 30;
        if (!hasReadCalendar()) {
            return needsPermissionError(Manifest.permission.READ_CALENDAR);
        }
        long now = System.currentTimeMillis();
        long horizon = now + 7L * 24 * 3600_000L; // 1 week

        String[] proj = new String[]{Events.DTSTART, Events.DTEND};
        String sel = Events.DTSTART + " >= ? AND " + Events.DTSTART + " < ? AND "
                + Events.DELETED + " = 0";
        String[] selArgs = {String.valueOf(now), String.valueOf(horizon)};

        long needMs = durationMinutes * 60_000L;
        long cursorTime = now;
        try (Cursor c = getContentResolver().query(Events.CONTENT_URI, proj,
                sel, selArgs, Events.DTSTART + " ASC")) {
            if (c == null) return error("Failed to query events");
            while (c.moveToNext()) {
                long evStart = c.getLong(0);
                long evEnd = c.isNull(1) ? evStart + 3600_000L : c.getLong(1);
                if (evStart - cursorTime >= needMs) {
                    return freeSlotJson(cursorTime, cursorTime + needMs,
                            durationMinutes);
                }
                if (evEnd > cursorTime) cursorTime = evEnd;
            }
        } catch (SecurityException se) {
            return needsPermissionError(Manifest.permission.READ_CALENDAR);
        }
        // No conflicting events in the horizon — next slot is right after the last one.
        return freeSlotJson(cursorTime, cursorTime + needMs, durationMinutes);
    }

    private String freeSlotJson(long start, long end, int durMin) {
        try {
            JSONObject o = new JSONObject();
            o.put("start", formatIso(start));
            o.put("end", formatIso(end));
            o.put("duration_minutes", durMin);
            return o.toString();
        } catch (JSONException e) {
            return error("JSON error");
        }
    }

    // ------------------------------------------------------------------
    // Write tool
    // ------------------------------------------------------------------

    /**
     * Creates an event on the first writable calendar the device has.
     * On stock Cuttlefish with no synced account, CalendarProvider still
     * exposes a local calendar for this purpose.
     */
    private String createEvent(String title, String start, String end,
            String description) {
        if (title == null || title.trim().isEmpty()) {
            return error("title is required");
        }
        if (start == null || start.trim().isEmpty()) {
            return error("start is required");
        }
        if (!hasWriteCalendar()) {
            String err = requestWriteCalendarOrError();
            if (err != null) return err;
        }
        long startMs = parseTime(start);
        if (startMs < 0) return error("could not parse start: " + start);
        long endMs = (end == null || end.isEmpty())
                ? startMs + 3600_000L : parseTime(end);
        if (endMs < 0) endMs = startMs + 3600_000L;

        long calId = firstWritableCalendarId();
        if (calId < 0) return error("no writable calendar found");

        ContentValues v = new ContentValues();
        v.put(Events.CALENDAR_ID, calId);
        v.put(Events.TITLE, title.trim());
        v.put(Events.DTSTART, startMs);
        v.put(Events.DTEND, endMs);
        v.put(Events.EVENT_TIMEZONE, TimeZone.getDefault().getID());
        if (description != null && !description.isEmpty()) {
            v.put(Events.DESCRIPTION, description);
        }
        try {
            Uri uri = getContentResolver().insert(Events.CONTENT_URI, v);
            if (uri == null) return error("insert returned null");
            long id = ContentUris.parseId(uri);
            JSONObject ok = new JSONObject();
            ok.put("status", "created");
            ok.put("id", id);
            ok.put("title", title.trim());
            ok.put("start", formatIso(startMs));
            ok.put("end", formatIso(endMs));
            return ok.toString();
        } catch (SecurityException se) {
            return needsPermissionError(Manifest.permission.WRITE_CALENDAR);
        } catch (Exception e) {
            Log.e(TAG, "createEvent failed", e);
            return error("create failed: " + e.getMessage());
        }
    }

    private long firstWritableCalendarId() {
        try (Cursor c = getContentResolver().query(Calendars.CONTENT_URI,
                new String[]{Calendars._ID, Calendars.CALENDAR_ACCESS_LEVEL},
                Calendars.CALENDAR_ACCESS_LEVEL + " >= "
                        + Calendars.CAL_ACCESS_CONTRIBUTOR,
                null, Calendars._ID + " ASC")) {
            if (c != null && c.moveToFirst()) {
                return c.getLong(0);
            }
        } catch (SecurityException ignored) {}
        return -1;
    }

    // ------------------------------------------------------------------
    // Permission handling — mirrors ContactsMcp's PermissionRequestActivity.
    // ------------------------------------------------------------------

    private boolean hasReadCalendar() {
        return checkSelfPermission(Manifest.permission.READ_CALENDAR)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasWriteCalendar() {
        return checkSelfPermission(Manifest.permission.WRITE_CALENDAR)
                == PackageManager.PERMISSION_GRANTED;
    }

    private String requestWriteCalendarOrError() {
        PermissionRequestActivity.Gate gate = PermissionRequestActivity.newGate();
        Intent i = new Intent(this, PermissionRequestActivity.class);
        i.putExtra(PermissionRequestActivity.EXTRA_PERMISSION,
                Manifest.permission.WRITE_CALENDAR);
        i.putExtra(PermissionRequestActivity.EXTRA_GATE_ID, gate.id);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "BAL blocked for permission request: " + e);
            return needsPermissionError(Manifest.permission.WRITE_CALENDAR);
        }
        boolean granted = gate.await(30, java.util.concurrent.TimeUnit.SECONDS);
        if (granted && hasWriteCalendar()) return null;
        return needsPermissionError(Manifest.permission.WRITE_CALENDAR);
    }

    private String needsPermissionError(String perm) {
        try {
            JSONObject e = new JSONObject();
            e.put("error", "needs_permission");
            e.put("permission", perm);
            e.put("package", "com.android.calendar.mcp");
            return e.toString();
        } catch (JSONException je) {
            return "{\"error\":\"needs_permission\"}";
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Window for a range keyword. Returns {startMs, endMs}. */
    private static long[] windowFor(String range) {
        Calendar cal = Calendar.getInstance();
        long now = System.currentTimeMillis();
        if ("tomorrow".equalsIgnoreCase(range)) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long start = cal.getTimeInMillis();
            return new long[]{start, start + 24 * 3600_000L};
        }
        if ("week".equalsIgnoreCase(range) || "this week".equalsIgnoreCase(range)) {
            return new long[]{now, now + 7 * 24 * 3600_000L};
        }
        // Default: today — from now until end of day.
        cal.set(Calendar.HOUR_OF_DAY, 23);
        cal.set(Calendar.MINUTE, 59);
        cal.set(Calendar.SECOND, 59);
        cal.set(Calendar.MILLISECOND, 999);
        return new long[]{now, cal.getTimeInMillis()};
    }

    /**
     * Best-effort time parser. Accepts ISO-like "2026-04-15 19:00",
     * "2026-04-15T19:00", bare dates, and a small set of relative
     * phrases ("tomorrow 7pm", "tonight 9pm"). Returns -1 on failure.
     */
    private static long parseTime(String s) {
        if (s == null) return -1;
        String t = s.trim();
        // Relative phrases first.
        long now = System.currentTimeMillis();
        Calendar cal = Calendar.getInstance();
        String lc = t.toLowerCase(Locale.ROOT);
        if (lc.startsWith("tomorrow")) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
            applyHourMinute(cal, lc);
            return cal.getTimeInMillis();
        }
        if (lc.startsWith("tonight") || lc.startsWith("today")) {
            applyHourMinute(cal, lc);
            long v = cal.getTimeInMillis();
            if (v < now) v += 24 * 3600_000L;
            return v;
        }
        // Absolute formats.
        String[] patterns = {
                "yyyy-MM-dd HH:mm",
                "yyyy-MM-dd'T'HH:mm",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd",
        };
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.ROOT);
                f.setTimeZone(TimeZone.getDefault());
                Date d = f.parse(t);
                if (d != null) return d.getTime();
            } catch (Exception ignored) {}
        }
        return -1;
    }

    private static void applyHourMinute(Calendar cal, String lc) {
        // Very loose: look for "N(pm|am)" or "N:MM".
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").matcher(lc);
        if (!m.find()) return;
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        String ampm = m.group(3);
        if ("pm".equals(ampm) && hour < 12) hour += 12;
        if ("am".equals(ampm) && hour == 12) hour = 0;
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
    }

    private static String formatIso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat(
                "yyyy-MM-dd HH:mm", Locale.ROOT);
        f.setTimeZone(TimeZone.getDefault());
        return f.format(new Date(ms));
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private static String error(String message) {
        try {
            JSONObject err = new JSONObject();
            err.put("error", message);
            return err.toString();
        } catch (JSONException e) {
            return "{\"error\":\"unknown\"}";
        }
    }
}
