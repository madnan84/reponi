package com.xr3ed.layarkacaxr.inner

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class LayarKacaXRPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider utama
        registerMainAPI(LayarKacaXR())

        // Video Extractors
        registerExtractorAPI(VideonodeExtractor())
        registerExtractorAPI(P2PExtractor())
        registerExtractorAPI(CastExtractor())
        registerExtractorAPI(TurbovidhlsExtractor())
        registerExtractorAPI(AbyssplayerExtractor())
        registerExtractorAPI(F16Extractor())
        registerExtractorAPI(Gn1r5nExtractor())
        registerExtractorAPI(Ntwwju5fbExtractor())
        registerExtractorAPI(EmturbovidExtractor())
        registerExtractorAPI(PlayerIframeExtractor())
        registerExtractorAPI(Jeniusplay())
        registerExtractorAPI(Majorplay())
        registerExtractorAPI(E2eMajorplay())
        registerExtractorAPI(M3u8Majorplay())
    }
}
