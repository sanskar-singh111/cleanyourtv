package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** What counts as an ordinary picture, and that anything the TV leaves unsaid doesn't. */
public class NightVideoTest {
    private static final String LAYERS = "   dataspace=V0_SRGB (142671872)\n      sideband stream=0x0\n";
    private static final String INPUTS = "  sessionStateMap: ITvInputSession -> SessionState\n  mCallbacks:\n";

    private static String skip(String layers, String inputs) {
        return NightVideo.skip(layers + "@@tv\n" + inputs + "@@end\n");
    }

    @Test
    public void anOrdinaryPicture() {
        assertNull(skip(LAYERS, INPUTS));
        assertNull("a TV without inputs", skip(LAYERS, "Can't find service: tv_input\n"));
    }

    @Test
    public void hdrAndDolbyVision() {
        for (String d : new String[]{"BT2020_PQ (163971072)", "BT2020_ITU_HLG", "BT2020", "DOLBY_VISION"}) {
            assertEquals(d, "hdr", skip(LAYERS + "   dataspace=" + d + "\n", INPUTS));
        }
        assertEquals("hdr", skip(LAYERS + "  HDR metadata types=1\n", INPUTS));
    }

    @Test
    public void anInput() {
        assertEquals("input", skip(LAYERS, "  sessionStateMap:\n      inputId: com.mediatek/.HdmiInputService/HW5\n  mCallbacks:\n"));
    }

    /** What a Mstar Xiaomi TV said on Home, with an ordinary video, and with HDR10 on YouTube. */
    @Test
    public void aRealTv() {
        String home = "      sideband stream=0x0 \n"
                + "      isOpaque=true hasProtectedContent=false dataspace=UNKNOWN (0) hdr metadata types=0 colorTransform=[[1.000]]\n"
                + "  FramebufferSurface: dataspace: Default(0)\n"
                + "RenderEngine last dataspace conversion: (Default) to (Default)\n"
                + "  SidebandStream\n";
        String video = "      sideband stream=0x0 \n      isOpaque=true dataspace=%s hdr metadata types=%d colorTransform=[[1.000]]\n";
        assertNull("Home", skip(home, INPUTS));
        assertNull("ordinary", skip(String.format(video, "V0_BT709 (281083904)", 0) + home, INPUTS));
        assertEquals("hdr", skip(String.format(video, "BT2020_ITU_PQ (298188800)", 3) + home, INPUTS));
        assertEquals("drawn by the chip", "unknown", skip(home + "      sideband stream=0xaa3bd0f0 \n", INPUTS));
        assertEquals("a layer of that kind", "unknown", skip(home + "      hwc: layer=0x0828 composition=SIDEBAND (5) dataspace=UNKNOWN\n", INPUTS));
    }

    @Test
    public void whatTheTvDoesNotSayIsNotAnOrdinaryPicture() {
        assertEquals("unknown", NightVideo.skip(null));
        assertEquals("unknown", NightVideo.skip(""));
        assertEquals("unknown", NightVideo.skip(LAYERS + "@@tv\n" + INPUTS));
        assertEquals("no layers", "unknown", skip("", INPUTS));
        assertEquals("inputs refused", "unknown", skip(LAYERS, ""));
        assertEquals("inputs cut off", "unknown", skip(LAYERS, "  sessionStateMap:\n"));
        assertEquals("too slow", "unknown", skip(LAYERS + "*** SERVICE 'SurfaceFlinger' DUMP TIMEOUT (4000ms) EXPIRED ***\n", INPUTS));
        assertEquals("refused", "unknown", skip(LAYERS + "Permission Denial: can't dump SurfaceFlinger\n", INPUTS));
        assertEquals("a tunnelled video", "unknown", skip(LAYERS + "  sideband stream=0xb400007\n", INPUTS));
    }
}
