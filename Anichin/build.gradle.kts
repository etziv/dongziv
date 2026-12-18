// Use an integer for version numbers
version = 1

cloudstream {
    description = "Nonton donghua sub Indo dari Anichin, lengkap dengan semua server dari dropdown episode."
    authors = listOf("etziv")

    /**
     * Status int as one of the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     **/
    status = 1

    tvTypes = listOf("Anime", "AnimeMovie", "OVA")

    requiresResources = false
    language = "id"

    iconUrl = "https://www.google.com/s2/favicons?domain=anichin.moe&sz=%size%"
}
