export const reviewFixture = [
    "package example",
    "import java.io.File",
    "import java.net.URI as Url",
    "import java.time.Instant",
    'fun label(input: Url) = "$input at ${Instant.EPOCH}"',
    "fun reviewShade() = 1",
    "fun sameFileShades() = reviewShade() + reviewShade()",
    "",
].join("\n");

export const peerFixture = "package example\nfun peerShade() = reviewShade()\n";

export const refactorFixture = [
    "package example",
    "fun heat(): Int {",
    "    return 3 + 4",
    "}",
    "private fun movableShade() = 9",
    "fun angled(): String {",
    '    val radius = "studio"',
    "    return radius",
    "}",
    "",
].join("\n");

export const moveDestinationFixture = "package example\nfun destinationAnchor() = 2\n";
export const memberFixture = "package example\ninterface Lighting { fun shade(): Int }\nclass DefaultLighting : Lighting {\n}\n";
export const javaFixture = "package studio;\nimport java.io.File;\npublic class GearPreview {}\n";
