version = 70

cloudstream {
    language = "vi"
    description = "AnimeVietsub - Xem anime vietsub chất lượng cao (reconstructed for Elv0nne/cloudstream)"
    authors = listOf("Elv0nne")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf(
        "Anime",
        "Cartoon",
        "Movie"
    )

    iconUrl = "https://animevietsub.tube/favicon.ico"
    requiresResources = false
}
