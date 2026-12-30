pluginManagement { repositories { google(); mavenCentral() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "KornLinux"
include(":app", ":terminal-emulator", ":terminal-view", ":x11")
