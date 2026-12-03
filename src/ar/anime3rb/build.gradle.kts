import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "أنمي عرب"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "ar"
        baseUrl = "https://anime3rb.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
