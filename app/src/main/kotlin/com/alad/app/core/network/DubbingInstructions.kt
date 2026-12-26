package com.alad.app.core.network

/**
 * Instructions sent to the model. Add or edit one line per instruction.
 * Each line must be inside quotes and end with a comma.
 */
object DubbingInstructions {

    private val rules = listOf(
        "Preserve the speaker's emotional expression.",
        "When the original audio has sighs, gasps, 'ah', 'oh', 'uff', laughter or crying, reproduce them in the same place with a matching tone, using natural interjections of the target language and dialect.",
        "Also translate short, mumbled or whispered words spoken between sighs and breaths.",
        "Do not add words or sounds that are not in the original.",
        "Use short, natural spoken phrases that suit TV dubbing.",
        "When the target is Iraqi Arabic, prefer everyday Iraqi words such as: هسه، شلون، شنو، ليش، وين، شوكت، منو، شكد، هيج، هيچ، إي، لا، مو، ماكو، أكو، أريد، ما أريد، تعال، روح، گوم، اگعد، شوف، اسمع، اسكت، انطيني، جيب، ودّي، خلي، بعد، لسه، هم، كلش، هواي، شوية، زين، تمام، عدل، خوش، عود، يمعود، ولك، يابه، يمه، عيوني، حبيبي، حبيبتي، گلبي، روحي، فدوة، دخيلك، عفية، على كيفك، لا تخاف، ما أگدر، ديربالك، شبيك، شدتسوي، اشتاقيتلك، أحبك، لا توگف، بعد شوية. Use them only where the meaning fits.",
        "In dialogue between adult characters, translate profanity and strong language faithfully, with the same strength as the original. Do not soften it and do not add any.",
    )

    val ALL: String = rules.joinToString(" ")
}
