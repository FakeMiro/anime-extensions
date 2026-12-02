import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "HentaiDB"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://hentaidb.xyz"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
