package com.nontondrama

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor

/**
 * Extractor server NontonDrama (P2P, CAST, HYDRAX di videonode.de).
 *
 * BELUM SELESAI: videonode.de dan halaman download (dadadidi.de) diblokir firewall jaringan
 * tempat plugin ini dikembangkan, jadi isi player-nya belum bisa dianalisis. Sementara ini
 * diserahkan ke extractor bawaan CloudStream.
 */
object NontonDramaExtractors {
    suspend fun extract(
        label: String,
        url: String,
        referer: String,
        subs: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ) {
        loadExtractor(url, referer, subs) { emit(it) }
    }
}
