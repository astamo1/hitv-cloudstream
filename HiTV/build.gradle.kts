// Use an integer for version numbers
version = 8

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

cloudstream {
    description = "HiTV - K-Dramas, TV series, movies and anime (hitvweb.org)"
    authors = listOf("hitv-cloudstream")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    language = "en"
    iconUrl = "https://hitvweb.org/favicon.ico"
}
