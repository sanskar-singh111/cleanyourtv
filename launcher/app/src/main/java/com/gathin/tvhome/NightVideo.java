package com.gathin.tvhome;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What's on the screen, as far as Night light needs to know: HDR or Dolby Vision, an HDMI input or Live TV, or
 * something that can't be told. Read from what Android reports about its layers and its TV inputs (the DUMP
 * permission, granted over ADB). Anything unclear counts as a reason to leave the picture alone.
 */
final class NightVideo {
    static final String READ = "dumpsys -t 4 SurfaceFlinger 2>&1 | grep -iE 'dataspace|sideband|hdr metadata|DUMP TIMEOUT|Permission Denial'; "
            + "echo @@tv; dumpsys -t 4 tv_input 2>&1 | sed -n \"/Can't find service/p; /DUMP TIMEOUT/p; /sessionStateMap/,/mCallbacks/p\"; "
            + "echo @@end";

    private static final Pattern HDR = Pattern.compile(
            "dataspace[=:]\\s*[^\\s,\\]]*(?:PQ|HLG|2020|2100|DOLBY)|hdr metadata types=[1-9]", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIDEBAND = Pattern.compile("sideband(?: stream=(\\S+))?", Pattern.CASE_INSENSITIVE);

    /** A Mstar TV's list of what its display chip can do, there on every screen. It says nothing about a layer. */
    private static final Pattern CAN_SIDEBAND = Pattern.compile("^[ \\t]*SidebandStream[ \\t]*$", Pattern.MULTILINE);

    private NightVideo() {}

    /** "hdr", "input", "unknown", or null when the picture is an ordinary one. */
    static String skip(String text) {
        if (text == null) return "unknown";
        int tv = text.indexOf("@@tv"), end = text.indexOf("@@end");
        if (tv < 0 || end < tv) return "unknown";
        String layers = text.substring(0, tv), inputs = text.substring(tv, end);
        if (HDR.matcher(layers).find()) return "hdr";
        if (inputs.contains("inputId:")) return "input";
        // Silence isn't "no input": the list of open sessions must be there whole, unless the TV has no inputs at all.
        boolean listed = inputs.contains("sessionStateMap") && inputs.contains("mCallbacks") || inputs.contains("Can't find service");
        if (!listed || text.contains("DUMP TIMEOUT") || layers.contains("Permission Denial")) return "unknown";
        if (!layers.toLowerCase(java.util.Locale.ROOT).contains("dataspace")) return "unknown";
        // A video the TV's own chip draws straight to the panel: Android can't say what format it's in.
        Matcher m = SIDEBAND.matcher(CAN_SIDEBAND.matcher(layers).replaceAll(""));
        while (m.find()) {
            String stream = m.group(1);
            if (stream == null || !stream.matches("0x0+|0|null|\\(nil\\)")) return "unknown";
        }
        return null;
    }
}
