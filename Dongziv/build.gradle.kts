// Use an integer for version numbers
version = 3

cloudstream {
    description = "Nonton donghua sub Indo dari beberapa sumber dalam satu katalog: judul yang sama digabung, episode saling melengkapi, server terbaik diutamakan."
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
