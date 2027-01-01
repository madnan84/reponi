package com.indo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class LK21Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(LK21())

        // Extractor selaras LayarKacaXR.kt (dengan label terpisah per resolusi)
        registerExtractorAPI(VideonodeExtractor())
        registerExtractorAPI(P2PExtractor())
        registerExtractorAPI(PlayerIframeExtractor())
        registerExtractorAPI(CastExtractor())
        registerExtractorAPI(TurbovidhlsExtractor())
        registerExtractorAPI(F16Extractor())
        registerExtractorAPI(Gn1r5nExtractor())
        registerExtractorAPI(Ntwwju5fbExtractor())
        registerExtractorAPI(AbyssplayerExtractor())

        // Alias kompatibilitas nama lama
        registerExtractorAPI(Lk21TurboExtractor())
        registerExtractorAPI(PlayCdnP2PExtractor())
        registerExtractorAPI(HowNetworkExtractor())
        registerExtractorAPI(AbyssExtractor())
        registerExtractorAPI(AbyassExtractor())
    }
}