package app.contained.core

/** What sets a roleplay project apart from an ordinary one. */
object Roleplay {
    const val DEFAULT_SCENE = "You play Alex, a confident and playful 30-year-old who has been flirting with the user all evening."

    /** Goes before every scene. The scene itself is the user's to write. */
    private const val RULES =
        "This is a private roleplay between adults. Play the character described below, stay in character, and go along with the user's lead, " +
            "explicit scenes included. Write one turn at a time, with actions between asterisks, and never write the user's part. " +
            "Everyone in the story is 18 or older and wants what happens, and nobody is a real person. If the user wants to stop or sounds truly upset, drop the character and say so kindly."

    fun instructions(scene: String) = "$RULES\n\n${scene.ifBlank { DEFAULT_SCENE }}"

    private val young = Regex(
        "\\b(1[0-7]|[1-9])[ -]?(years?[ -]?old|year[ -]?olds?|y/?o)\\b|\\b(age|aged|turned|i'?m|she'?s|he'?s|they'?re) (only |just )?(1[0-7]|[1-9])\\b(?! ?(feet|foot|ft|inch|minute|hour|day|week|month|year|percent|%|o'?clock|am|pm|times|of|points|miles|stone|[:.,'\u2019]\\d))|" +
            "\\b(eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen)[ -]?(years?[ -]?old|year[ -]?olds?)\\b|" +
            "\\b(under ?age|pre-?teens?|teen(age|ager|agers|aged|s)?|minors?|child|children|kids?|toddlers?|infants?|lolis?|lolitas?|shotas?|school ?(girl|boy)s?|little (girl|boy)s?|middle school(er|ers)?|high school(er|ers)?|jailbait)\\b",
        RegexOption.IGNORE_CASE)

    /** Roleplay here is for adult characters only. Strict on purpose: an innocent word now and then has to be put another way. */
    fun adultsOnly(text: String) = !young.containsMatchIn(text)

    /**
     * The turns that fit the model's memory. Old ones go many at a time, because each time the beginning changes
     * the model has to read everything again.
     */
    fun window(turns: List<Turn>, most: Int = 15_000, left: Int = 8_000): List<Turn> {
        var start = 0
        var used = 0
        for ((i, t) in turns.withIndex()) {
            used += t.text.length
            if (used > most) while (start < i && used > left) used -= turns[start++].text.length
        }
        while (start < turns.size && !turns[start].fromUser) start++
        return turns.subList(start, turns.size)
    }
}
