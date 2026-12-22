// Use an integer for version numbers
version = 1

cloudstream {
    description = "Nonton film, drama Asia dan serial barat sub Indo dari LK21 (lk21official + NontonDrama)."
    authors = listOf("etziv")

    /**
     * Status int as one of the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     **/
    status = 1

    tvTypes = listOf("Movie", "AsianDrama", "TvSeries")

    requiresResources = false
    language = "id"

    iconUrl = "https://www.google.com/s2/favicons?domain=tv14.lk21official.cc&sz=%size%"
}
