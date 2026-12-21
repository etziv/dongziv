// Use an integer for version numbers
version = 2

cloudstream {
    description = "Nonton drama Asia dan serial barat sub Indo dari NontonDrama (LK21)."
    authors = listOf("etziv")

    /**
     * Status int as one of the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     **/
    status = 1

    tvTypes = listOf("AsianDrama", "TvSeries")

    requiresResources = false
    language = "id"

    iconUrl = "https://www.google.com/s2/favicons?domain=tv1.nontondrama.vip&sz=%size%"
}
