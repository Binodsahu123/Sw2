pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "Swift Browser"

include(
  ":app",
  ":adblock-rust-engine",
  ":ai-engine",
  ":analytics-core",
  ":antivirus-engine",
  ":audio-engine",
  ":backup-engine",
  ":battery-saver-engine",
  ":bookmark-engine",
  ":browser-engine",
  ":cookie-engine",
  ":database-core",
  ":data-saver-engine",
  ":desktop-engine",
  ":developer-tools-engine",
  ":download-engine",
  ":download-ui-engine",
  ":extension-engine",
  ":extension-v8-runtime",
  ":history-engine",
  ":image-engine",
  // ":kiwi-extension-engine", // Temporarily deactivated per user request; core extensions use :extension-engine + :extension-v8-runtime
  ":network-core",
  ":network-stats-engine",
  ":news-engine",
  ":notification-engine",
  ":password-engine",
  ":permission-engine",
  ":privacy-shield-engine",
  ":private-mode-engine",
  ":private-storage-engine",
  ":reader-engine",
  ":search-engine",
  ":security-engine",
  ":settings-engine",
  ":tab-engine",
  ":translate-engine",
  ":ui-core",
  ":video-engine",
  ":vpn-engine",
  ":weather-engine",
  ":web-studio"
)
