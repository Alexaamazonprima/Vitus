package dev.sphere360.app.flavor

import dev.sphere360.app.capture.CaptureMode

/**
 * Easter-egg text (Evangelion, Bakemonogatari, Scum's Wish). UI only: nothing here is ever written into
 * the stitched photo, its metadata or the stitching report. Can be switched off in Settings.
 * Quotes are short, attributed lines (fan translations vary); everything else is parody.
 */
object Flavor {
    /** Rotating lines shown under the progress bar while stitching. */
    val loading = listOf(
        // ---- Evangelion
        "MAGI consensus: Melchior, Balthasar and Casper are voting on your camera poses.",
        "Sync ratio climbing… your photos are lining up.",
        "Human Instrumentality Project: merging every frame into a single being.",
        "Deploying an AT Field along the blend seams.",
        "Pattern orange. Not an Angel – just a lot of feature points.",
        "Unit-01 is on internal battery. Plenty left, no need to panic.",
        "NERV HQ reports: all frames accounted for.",
        "Gendo, hands folded: “Everything is proceeding according to the scenario.”",
        "Shinji: “I mustn't run away.” The stitcher mustn't either.",
        "Asuka: “Anta baka?!” – No, just thorough.",
        "Rei doesn't know what to feel right now. The progress bar does: hope.",
        "Misato's next-episode promise: “Service, service!” – a sharper sphere.",
        "SEELE has approved the blend. Monolith 01 is still talking.",
        "Kaworu would call the multi-band blender the culmination of Lilin culture.",
        // ---- Bakemonogatari
        "Stitching with the patience of a vampire waiting at Mister Donut.",
        "Hanekawa: “I don't know everything. I just know what I know.” The bundle adjuster knows where every photo goes.",
        "Oshino: “People just get saved on their own.” Photos need a little help.",
        "Oshino: “You look energetic – did something good happen?” Yes: your sphere.",
        "Hachikuji: “Shitsurei, kamimashita.” The stitcher hasn't stumbled once.",
        "Scanning the overlaps for oddities…",
        "No Shaft head tilts were harmed in the making of this panorama.",
        "Hachikuji got lost again. The gyroscope didn't.",
        "Senjougahara put the stapler away. It's safe to wait.",
        "A crab stole Senjougahara's weight. This stitcher only borrows your RAM.",
        "Shinobu is counting donuts. You can count feature matches instead.",
        // ---- Scum's Wish
        "No frame here is anyone's substitute – they all end up together.",
        "Unlike Hanabi and Mugi, these photos actually belong together.",
        "Unrequited overlap? Not on this sphere.",
        "Every frame gets a happy ending here. Rare for Scum's Wish.",
        "Rule between frames: if one finds a better match, the bundle adjuster ends it. Cleanly.",
        "Nothing is more disgusting than a seam you didn't ask for. Blending it away…",
        "Hanabi's onii-chan never looked back. Your camera looked in every direction.",
    )

    /** One of these greets you on the home screen. */
    val homeGreetings = listOf(
        "Oshino: “You look energetic – did something good happen?”",
        "Welcome back to NERV HQ. Unit-01 is ready to capture.",
        "Get in the robot – I mean, pick a direction.",
        "Today's oddity: an entire room fitting into one photo.",
        "No substitutes today – only full spheres.",
        "Hachikuji: “Shitsurei, kamimashita.” …Welcome back.",
    )

    // ---- capture screen
    fun rollHint(mode: CaptureMode) =
        if (mode == CaptureMode.PORTRAIT) "Hold the phone upright – no Shaft head tilt"
        else "Hold the phone level – save the head tilt for Shaft"

    const val HOLD_STILL = "“I mustn't run away.” – hold still…"
    const val SHOOTING = "Sync ratio 100% – hold still…"
    const val TOO_FAST = "Anta baka?! Slow down…"
    const val ALL_DONE = "Congratulations!"
    const val UNDO = "Shitsurei, kamimashita. (Last photo removed.)"
    const val EXPOSURE_SUFFIX = " · MAGI metering"
    /** Prefix for very large turns. */
    const val LOST = "Lost like Hachikuji? "

    fun discardText(photos: Int) =
        "“Nothing is more disgusting than being loved by a sphere you don't love.”\n\n" +
            "You've taken $photos photos. They'll be deleted."

    val tutorialFootnotes = listOf(
        "Oshino: “People just get saved on their own.” Your photos still need you to stand still.",
        "Don't get lost like Hachikuji – the arrow always knows the way.",
        "Fill the sphere, complete Instrumentality. No Third Impact required.",
    )

    // ---- after the last photo
    const val CAPTURED_TITLE = "Operation Yashima: complete."
    const val CAPTURED_TEXT = "Misato: “Good work.” Now – build it here, or let NERV handle it in the background?"

    // ---- results
    const val DONE_TITLE = "Congratulations!"
    const val DONE_TEXT = "Instrumentality complete – your 360° photo is ready."
    const val DONE_CLAP = "(Everyone is clapping.)"
    const val FAILED_TEXT = "Pattern blue: the stitch didn't survive this one."
    const val SAFE_MODE_TEXT = "Switching to internal power: safe mode uses less memory and fewer cores."
    const val BACKGROUND_TOAST = "Stitching in the background. NERV will call you when it's done."
    const val DELETE_TEXT =
        "“Nothing is more disgusting than being loved by a photo you don't love.”\n\n" +
            "It's removed from the app. Copies already saved to your gallery or Google Photos stay."

    // ---- other screens
    const val EMPTY_GALLERY = "No 360° photos yet – lonelier than a Scum's Wish ending."
    const val PERMISSIONS_SUBTITLE = "Gendo mode: grant them, or go home."
    const val MAGI_FOOTER = "MAGI vote: Melchior, Balthasar and Casper approve these settings (3/3)."
    const val HANEKAWA_FOOTER = "Hanekawa: “I don't know everything. I just know what I know.” Same goes for this app – it knows what your sensors know."
}
