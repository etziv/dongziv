// Use an integer for version numbers
version = 2

cloudstream {
    description = "Donghua sub Indo dari beberapa sumber (Anichin + DonghuaFast) dalam satu katalog: judul yang sama digabung, server dari semua sumber."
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
