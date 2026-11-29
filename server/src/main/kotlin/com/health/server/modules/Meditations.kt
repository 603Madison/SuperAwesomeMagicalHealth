package com.health.server.modules

import com.health.api.BreathPacing
import com.health.api.Meditation
import com.health.api.MeditationKind
import com.health.api.MeditationStep
import kotlin.math.roundToInt

/**
 * The guided meditations, written for this app to be heard at bedtime: steady, gentle guidance, a
 * few seconds of quiet between steps, and longer rests only near the end. Plain and for anybody:
 * eyes open or closed, any position, stop any time, skip whatever doesn't suit; nothing about what a
 * body is or must feel like, nothing gendered, and no promises about health.
 *
 * Each kind comes in 5, 10 and 15 minutes from one script: a step marked 5 is in all three, 10 in
 * the 10 and 15, 15 only in the longest, so the shorter ones are a subset of the longer and share
 * their recordings ([MeditationAudio]). Each step's quiet is written with it; [build] stretches or
 * shrinks it a little (never below 4 seconds, never above 12, or 25 for a rest) so each lands on its
 * length, heard in the default voice. Steps with a pacer are a short spoken cue, then a breath or
 * two, then a beat: the voice keeps company through the breathing.
 *
 * Ids are stable ("wind-down-10"): sessions keep them. Never rename one.
 */
object Meditations {
    val LENGTHS = listOf(5, 10, 15)

    /** The quiet after a step: at least this, and at most [MAX_PAUSE], or [MAX_REST] for a step written as a rest. */
    const val MIN_PAUSE = 4
    const val MAX_PAUSE = 12
    const val MAX_REST = 25

    /** The beat after a breathing cue's pacer, before the next cue. */
    const val CUE_PAUSE = 1

    /** For steps not yet recorded: about how fast the default voice reads, with its quiet between sentences. */
    private const val WORDS_PER_SECOND = 2.3

    /** How far the written quiet may be stretched or shrunk to land on a length. */
    private const val STRETCH_MIN = 0.7
    private const val STRETCH_MAX = 1.6

    /**
     * A step as written: [from] is the shortest length it's in (5, 10 or 15); [pause] the quiet
     * after it (more than [MAX_PAUSE] makes it a rest); a [breath] makes it a cue for the pacer.
     */
    private class Beat(val from: Int, val say: String, val pause: Int, val breath: BreathPacing? = null)

    private fun b(from: Int, say: String, pause: Int = 7) = Beat(from, say, pause)

    /** A breathing cue: [say], then [rounds] slow breaths (in for 4, out for 6) with the pacer. */
    private fun cue(from: Int, say: String, rounds: Int = 2) = Beat(from, say, CUE_PAUSE, BreathPacing(4, 0, 6, rounds))

    /** How every meditation begins: brief, and the same words (and recordings) in each. */
    private val OPENING = listOf(
        b(5, "Welcome. Find a way to rest that's comfortable for you, lying down or sitting up. You can change position any time you like.", 5),
        b(5, "Close your eyes if that feels right, or keep them open and let your gaze rest softly on one spot. You can stop at any time.", 6),
        b(10, "There's nothing to get right here. If your mind wanders, that's just what minds do. Each time you notice, you can gently come back.", 6),
    )

    private val SCRIPTS: Map<MeditationKind, Pair<String, List<Beat>>> = mapOf(
        MeditationKind.WIND_DOWN to ("Setting the day down, softening, and settling for sleep." to listOf(
            b(5, "This is time for you, at the end of the day. Nothing to do but listen, and rest.", 6),
            b(5, "Let yourself arrive. The day has been long, in its own way, and it's nearly over now.", 6),
            b(5, "Notice where you're resting, and what's holding you up. A mattress, a cushion, a chair. Let it take a little more of your weight."),
            b(10, "Notice the places where you're supported, underneath you and behind you. You don't have to hold yourself up right now. That job is done for today."),
            b(15, "Notice the air around you, warm or cool. Perhaps the weight of a blanket, or the soft give of a pillow."),
            b(5, "If it's comfortable, take one slower breath in. And let it go, with a long, easy sigh."),
            b(10, "And once more, only if you'd like. Slowly in. And a long, soft breath out."),
            b(5, "Then let your breathing go back to its own pace. It knows what to do.", 6),
            b(10, "Notice the rise and fall of it, small and steady, wherever you feel it most.", 7),
            b(10, "Now notice the sounds around you. Something close, perhaps, and something further away."),
            b(15, "A hum, a hush, a car going by, the creak of the building settling. Whatever is there, let it come and go."),
            b(10, "The sounds don't need anything from you. Let them stay in the background, like the sea, heard from far away.", 8),
            b(15, "If a sound is sudden or loud, that's alright. Notice it, and let it fade away again, like a ripple on a pond.", 8),
            b(15, "And underneath the sounds, notice the quiet. It's been there all along.", 9),
            b(5, "Now let the day come to mind, just for a moment. Not the details. Just the shape of it."),
            b(5, "Whatever happened today, it's done now. You can say to it, quietly: yes, that happened. And now I'm resting.", 8),
            b(10, "You don't need to solve anything tonight. Whatever needs thinking about will still be there tomorrow, when you're rested.", 8),
            b(10, "Picture a shelf, or a drawer, or a box with a lid. One by one, let the pieces of the day go in."),
            b(15, "The conversations. The jobs, finished and unfinished. The things you're still turning over.", 8),
            b(10, "When they're all inside, close it gently. They'll keep until morning. You don't need to carry them tonight.", 8),
            b(15, "If one slips back out, that's alright. Thank it for trying to help, and put it back. As many times as it takes.", 8),
            b(5, "You've done what you could today. That's enough. You're allowed to stop now.", 8),
            b(5, "Let your attention come back to here and now. This bed, or this chair. This quiet."),
            b(5, "Now let your breathing be however it is. You don't need to change it at all.", 6),
            b(10, "Just notice it. The air coming in. The air going out. Its own steady rhythm."),
            b(15, "Notice the small pause at the end of each breath out, before the next one comes. A tiny moment of rest.", 8),
            b(15, "There's no right way to breathe. Whatever your breath is doing is fine."),
            b(10, "Each breath out can be a little letting go. A little softer. A little heavier.", 8),
            b(5, "Let your face soften. The space between your eyebrows. The skin around your eyes.", 6),
            b(5, "Let your jaw loosen, so your teeth part a little, and your tongue rests easy in your mouth."),
            b(10, "Let your throat be soft, and the back of your neck."),
            b(15, "Let your cheeks go loose, and the small muscles around your mouth. Nothing to hold in place."),
            b(5, "Let your shoulders drop, even a tiny amount. A tiny amount is plenty."),
            b(10, "Let your back widen against whatever is beneath you, as if it's melting, very slowly, into it.", 8),
            b(15, "Let your arms be heavy, resting wherever they are, as far as they go.", 8),
            b(5, "Anywhere you're still holding on, see if it can let go by the smallest amount. You don't have to make it happen.", 8),
            b(10, "Each time you breathe out, there's a little less to hold.", 8),
            b(15, "And if part of you wants to stay watchful, that's alright too. It can rest whenever it's ready.", 8),
            b(10, "Now imagine a slow, gentle warmth, like late sunlight through a window. It settles wherever it's welcome.", 8),
            b(10, "It reaches your shoulders first, and then spreads down your back, slowly, like honey.", 8),
            b(15, "It moves at its own pace, softening as it goes. There's no hurry tonight.", 8),
            b(15, "Nothing is waiting for you. Nobody needs anything from you right now. This time is yours.", 9),
            b(5, "If thoughts drift in, let them pass like clouds across a night sky. You can watch them go. You don't need to follow.", 8),
            b(10, "Some are big and some are small. Some move quickly, some slowly. They all pass, and the sky stays just as it is.", 9),
            b(15, "If you find you've followed one, that's fine. Just notice where you are, and come back to the sky.", 8),
            b(15, "Wide, and dark, and calm, with plenty of room for everything.", 9),
            b(15, "Your thoughts can come and go up there, and you can stay down here, resting.", 9),
            b(10, "Come back to the feeling of being held. The weight of you, resting. The breath, moving by itself.", 9),
            b(10, "Let the bed or chair hold all of you now. You don't have to help.", 9),
            b(5, "With each breath out, let yourself sink a little further. Heavier. Softer. Quieter.", 9),
            b(15, "Heavier, and softer. And quieter still.", 10),
            b(10, "Let your breathing slow, if it wants to. Long and easy, like the tide going out.", 9),
            b(10, "The day is behind you now. The night is here, slow and kind.", 10),
            b(15, "There's nothing to do, and nowhere to be. Only this breath, and then the next.", 10),
            b(15, "Soft and slow. Soft and slow.", 10),
            b(10, "Let the quiet grow around you, like a soft blanket being drawn up.", 10),
            b(5, "You've given yourself these quiet minutes, and that's enough.", 9),
            b(5, "Stay here as long as you like, and let sleep come when it's ready.", 15),
        )),
        MeditationKind.BODY_SCAN to ("Noticing each part of you in turn, without needing to change a thing." to listOf(
            b(5, "We'll move our attention slowly through the body, one part at a time. You don't need to feel anything in particular, or change anything at all.", 6),
            b(5, "If a part of you is hard to feel, or you'd rather not rest there, skip it and move on. You're always free to choose.", 6),
            b(10, "If you'd like an anchor, notice one place where you're touching something steady, like the bed or the floor. You can come back to it any time."),
            b(5, "Start at the very top of your head. Notice whatever is there. Warmth, coolness, tingling, or nothing much at all. Nothing much is fine too."),
            b(5, "Let your scalp soften, as if warm sunlight is resting there, very lightly."),
            b(15, "Let your attention rest there lightly, the way a leaf rests on still water. No pressure. Just noticing."),
            b(5, "Move down to your forehead. Let it be smooth and wide. Notice your eyebrows, and the space between them.", 6),
            b(10, "Notice your temples, at the sides of your forehead. Let them be soft and cool."),
            b(10, "Notice the area around your eyes. Let the small muscles there go soft. If your eyes are closed, let your eyelids grow heavy."),
            b(10, "Your cheeks. Your nose. The air moving in and out, a little cool on the way in, a little warmer on the way out."),
            b(15, "Notice your lips, resting together or slightly apart, whichever is comfortable."),
            b(5, "Notice your mouth and jaw. Let your teeth part a little, and let your tongue rest wherever it's comfortable."),
            b(15, "Let the hinge of your jaw, just in front of your ears, soften and let go."),
            b(15, "Notice your ears, and the sides of your head. Let them be soft, and let the sounds of the room come and go."),
            b(5, "Now your neck and throat. They hold your head up all day. For now, let whatever is beneath you do that work."),
            b(10, "Let the back of your neck lengthen a little, and soften."),
            b(5, "Your shoulders. They often carry the day. Let them be heavy. Let them sink, just a little, away from your ears.", 8),
            b(5, "Notice your arms, from the shoulders down, as far as they go. The upper arms. The elbows. The forearms."),
            b(10, "Then on to wherever your arms end. Wrists, hands, fingers. Notice any warmth, any tingling, or simply stillness."),
            b(10, "Let your arms grow heavy, as though they're sinking into whatever is beneath them.", 8),
            b(5, "Now bring your attention to the middle of your body. Your chest, your belly, your back.", 6),
            b(15, "Notice your chest. The front of it, and the sides. Let it be soft."),
            b(5, "Notice the gentle movement as you breathe. Rising, and falling. Or, if that's hard to feel, simply the weight of you resting down.", 8),
            b(15, "Notice your belly. Let it be soft. Let it rise and fall however it likes.", 8),
            b(10, "There's no need to breathe in any special way. Let your body breathe itself.", 8),
            b(5, "With each breath out, let the middle of you soften a little more.", 8),
            b(15, "Notice the rhythm of it, slow and steady, like waves on a quiet shore.", 8),
            b(10, "Notice your back. The upper back, between the shoulder blades. The middle of your back. The lower back."),
            b(10, "Notice where your back meets whatever you're lying or sitting on. Let it hold you. Let it take your weight.", 8),
            b(15, "If there's an ache or a tightness anywhere, you don't have to fix it. Let it be there, and let the rest of you soften around it.", 8),
            b(15, "If your attention wanders, that's alright. Just come back to wherever you left off."),
            b(5, "Now your hips, and the base of your body. Let them be heavy, and well supported."),
            b(10, "Notice the weight of them, sinking down, and let whatever holds you take it."),
            b(5, "Let your attention travel down through your legs, as far as they go, all the way to the very ends."),
            b(15, "Notice the tops of your legs, heavy and warm."),
            b(10, "The backs of your legs, resting down. Your knees, soft. Your ankles and feet, if that's where they end, warm or cool."),
            b(5, "Let your legs grow heavy and still, the way they do at the end of a long day.", 8),
            b(15, "Notice the very ends of you, wherever they are. Even there, let everything rest.", 8),
            b(5, "Now notice your whole body at once, from top to bottom. Resting. Breathing. Held.", 9),
            b(10, "Like a slow, warm wave, let one breath move all the way through you, from the top of your head to the very ends.", 9),
            b(15, "And back again, up from the ends, through your middle and your shoulders, all the way to the top of your head.", 9),
            b(15, "And another, slow and gentle. Nothing to force.", 9),
            b(10, "If any place still feels tight, breathe towards it kindly, without needing it to change.", 9),
            b(10, "Let your whole body feel heavy and warm, like sand at the end of a sunny day.", 9),
            b(15, "Let the edges of you go soft, until it's hard to tell where you end and the bed or chair begins.", 10),
            b(15, "Like a stone settling on a riverbed, let yourself come to rest.", 10),
            b(15, "Heavy, warm and still. Everything noticed. Nothing more to do.", 10),
            b(15, "If you're still awake, that's fine. Resting like this is worth it for its own sake.", 10),
            b(10, "There's nothing more to notice now, and nothing to do. Just rest.", 9),
            b(5, "That's all of you, noticed, from top to bottom. Thank yourself for taking the time.", 9),
            b(5, "Let your attention spread out and go soft. Stay here, and drift whenever you're ready.", 15),
        )),
        MeditationKind.BREATHING to ("Easy breaths, a little longer out than in, with a voice and a pacer to follow." to listOf(
            b(5, "We'll breathe slowly together, a little longer out than in. Breathe through your nose or your mouth, whichever is easier.", 5),
            b(5, "If the count ever feels too long, go at your own pace and just follow the shape. If slow breathing feels uncomfortable at any point, let it go and breathe as you normally do. You're always in charge.", 6),
            b(5, "If your eyes are open, there's a circle to follow. If they're closed, just follow my voice.", 4),
            cue(5, "Let's begin. Breathe in gently, for four. And out, slowly, for six.", 1),
            cue(5, "In, two, three, four. And out, two, three, four, five, six.", 1),
            cue(5, "Again. In, two, three, four. And out, two, three, four, five, six.", 1),
            cue(5, "Softly in. And a long, easy breath out."),
            cue(5, "In, filling up gently. And out, letting go."),
            cue(5, "Let the breath out be the longest part, like a slow sigh."),
            cue(5, "In. And slowly, all the way out."),
            cue(10, "Nothing to force. Just a little slower than usual."),
            cue(5, "In, softly. And out, letting your shoulders drop."),
            b(5, "Now let your breathing go back to its own rhythm. Notice how it feels.", 8),
            b(10, "Notice the cool air coming in, and the warm air going out. If following the breath doesn't suit you, rest your attention on a sound in the room instead.", 9),
            b(15, "Notice the moment where one breath ends and the next begins. You don't have to make it happen. It comes on its own.", 9),
            b(15, "Let your shoulders soften, and your jaw. Let the bed or chair hold you.", 8),
            cue(10, "Let's take some more slow breaths together. In for four, and gently out for six.", 1),
            cue(10, "In, two, three, four. Out, two, three, four, five, six.", 1),
            cue(10, "Softly in. And a long breath out, as if you're cooling a warm drink."),
            cue(10, "In. And out. Let each breath out carry a little of the day away."),
            cue(10, "In, gently, through the nose if that's easy. And slowly out."),
            cue(10, "Let the breath in be cool and light. Let the breath out be warm and slow."),
            cue(15, "If your mind has wandered, that's fine. Come back with the next breath in."),
            cue(10, "In. And all the way out, until the breath is quite finished."),
            cue(15, "Let your middle soften as you breathe in, and settle as you breathe out."),
            cue(10, "One more like that. In. And all the way out.", 1),
            b(10, "And let your breathing find its own way again. There's nothing you need to do.", 9),
            b(15, "Each breath out can be like setting something down. A bag you've carried all day, put down at last.", 9),
            b(10, "Notice whatever is here now. Warmth, or heaviness, or quiet. Or nothing much at all. All of it is fine.", 9),
            b(15, "Let your breathing rest for a while, just as it is. Slow, or quick, or somewhere in between.", 9),
            cue(15, "One last round, slow and easy. In for four, out for six.", 1),
            cue(15, "In, two, three, four. Out, two, three, four, five, six.", 1),
            cue(15, "Softly in. And slowly, slowly out."),
            cue(15, "In, like a wave coming up the sand. Out, like it slipping back."),
            cue(15, "In. And let it go."),
            cue(15, "Let each breath be a little quieter than the last."),
            cue(15, "Slower still, if it's comfortable. In. And a long, long breath out."),
            cue(15, "In. And out."),
            cue(15, "Last one. In. And out.", 1),
            b(15, "Let your breathing go wherever it likes now. You don't need to count any more.", 9),
            b(5, "That's all for now. Let your breath be easy and unhurried.", 9),
            b(5, "Stay here as long as you like, and let sleep find you.", 15),
        )),
        MeditationKind.DRIFTING_OFF to ("A quiet evening garden to drift into sleep with." to listOf(
            b(5, "This one is a slow, quiet picture to drift off with. If imagining isn't your thing, let the words wash past you. You don't need to follow them.", 6),
            b(5, "Picture somewhere calm at the end of a long, warm day. A garden, perhaps, with the light fading and the air soft and still.", 8),
            b(10, "The sun has just gone down behind the trees. The sky is still bright at the edges, gold and pale pink.", 8),
            b(10, "You come to an old wooden gate. It opens easily, and swings closed behind you with a gentle click.", 8),
            b(15, "Inside, the rest of the world feels further away. The sounds of the day are muffled, as if they're on the other side of a hill.", 8),
            b(5, "The paths here are wide and level, and easy to follow. You can wander, or rest, or simply be there. There's no hurry, and nowhere you need to be.", 8),
            b(10, "You might be walking, or drifting slowly along, or just watching from where you are. Whatever is easiest.", 8),
            b(5, "The air is mild, not warm and not cool. Just right. It's the kind of quiet that's easy to be in.", 8),
            b(15, "The path is edged with low hedges and flowers closing up for the night. Their colours are soft in the dusk.", 8),
            b(10, "Somewhere, wind chimes ring very faintly, and then go quiet again.", 8),
            b(5, "Small lanterns come on, one by one, along the edges of the path. Their light is gentle and golden.", 9),
            b(10, "They sway a little in the breeze, and their light moves softly over the leaves.", 8),
            b(15, "Each one makes a small, warm circle on the path, and the next is never far away.", 8),
            b(10, "Somewhere nearby, water trickles slowly over smooth stones. It has been running like that for a very long time.", 9),
            b(5, "Ahead, a small wooden bridge crosses a slow, clear stream. Its boards are smooth and solid, still warm from the day.", 8),
            b(10, "You cross slowly, at whatever pace suits you. There's no hurry here.", 8),
            b(15, "Halfway, you pause and look down. The water is shallow and clear, catching the lantern light as it goes.", 9),
            b(15, "Leaves drift on the water, turning slowly, carried along without any effort at all.", 9),
            b(10, "The water runs on beneath you, unhurried. It doesn't need anything from you.", 9),
            b(5, "On the other side, the path leads on, softer now, into a wide, quiet meadow.", 8),
            b(15, "Long grass moves gently, silver in the last of the light. Here and there, small white flowers have closed for the night.", 9),
            b(10, "Fireflies begin to glow in the long grass, tiny and slow, blinking on and off.", 9),
            b(15, "One drifts close, glows for a moment, and floats away again.", 9),
            b(10, "There's a scent in the air you like. Cut grass, or rain on warm stone, or flowers, or just the cool of the evening.", 9),
            b(10, "The sounds of the garden are soft and far apart. A rustle. A drip of water. Then quiet.", 9),
            b(5, "You find a comfortable place to rest. A bench, a hammock, a soft patch of grass. It's just the right size, and it holds you well.", 9),
            b(10, "You settle into it, and it takes your weight completely. You don't have to hold anything up.", 9),
            b(15, "A light blanket is there if you'd like it. It's exactly as warm as you want.", 9),
            b(5, "Let yourself sink into it. Nothing to hold. Nothing to carry. You've arrived.", 9),
            b(15, "Beside you, a little way off, the stream murmurs on.", 9),
            b(5, "Above you, the sky turns from blue to a deep, velvet blue. The first stars appear, faint and far away.", 10),
            b(10, "One, and then another. And then too many to count. You don't need to count them.", 10),
            b(10, "The stars are soft, not sharp. They glimmer gently, far, far above.", 10),
            b(15, "They're very old, and very patient. They'll be there all night, keeping watch while you rest.", 10),
            b(15, "A soft breeze moves through the trees. The leaves whisper, and then go quiet again.", 10),
            b(15, "Somewhere far off, a bird calls once, softly, and the garden settles a little deeper into the night.", 10),
            b(15, "Then the quiet comes back, deeper than before.", 10),
            b(5, "The air smells of cool grass and night. Everything is slowing down.", 10),
            b(5, "The garden is safe and quiet. It looks after itself. There's nothing for you to do here but rest.", 10),
            b(10, "You don't have to remember any of this. You don't have to do anything at all.", 10),
            b(10, "The stream keeps its slow song. The lanterns glow. Everything is settling for the night, and so can you.", 11),
            b(15, "Your breathing slows to match the garden. In, like the breeze. Out, like the water.", 11),
            b(15, "The lanterns along the path glow a little lower, as if they're getting sleepy too.", 11),
            b(15, "Each sound is softer than the last. Each thought is a little further away.", 12),
            b(15, "Further and further away. Softer and softer.", 12),
            b(10, "The lanterns dim, one by one, until there's only a warm glow at the edges of things.", 12),
            b(5, "Warm, and heavy, and still. Held by the garden, and by the night.", 12),
            b(10, "If you're still awake, that's alright. Just keep resting here. Resting is enough.", 12),
            b(5, "Stay in the garden as long as you like. Let the picture fade whenever it wants to.", 20),
            b(5, "And let sleep come.", 20),
        )),
        MeditationKind.GRATITUDE to ("Looking back gently for something from today that was okay." to listOf(
            b(5, "In a little while, we'll look back gently over today, for something that was okay, or good, even something very small.", 6),
            b(5, "If today was hard, and nothing comes, that's alright. You can simply rest and listen. There's no wrong way to do this."),
            b(5, "First, let yourself settle. Notice what's holding you up, and let it take your weight."),
            b(5, "Let your shoulders soften, and your jaw. There's nowhere you need to be."),
            b(10, "Let your breathing be easy. Slow, if it wants to be. Or just as it is."),
            b(15, "Notice the room around you. The light, or the dark. The temperature of the air. The quiet.", 8),
            b(10, "Notice the sounds around you, and the quiet between them."),
            b(15, "Let the day drift back past you slowly, like scenery from a train window. No need to stop anywhere yet.", 8),
            b(5, "Now bring to mind one small thing from today that was okay. A taste, a sound, a warm drink, a moment of quiet. It doesn't need to be big.", 9),
            b(10, "Maybe the first sip of something warm. A song you heard. A minute sitting down. Something that made you smile, even a little.", 9),
            b(10, "It might be something you nearly didn't notice at the time.", 8),
            b(15, "A patch of sunlight. A smell from a kitchen. A moment when nothing went wrong.", 8),
            b(5, "Stay with it for a moment. Where were you? What could you see, or hear? Was it warm, or cool?", 9),
            b(10, "Let the memory come into focus, gently, like a picture slowly getting clearer.", 9),
            b(15, "Notice any small details. A colour. A smell. The way the light was.", 9),
            b(15, "Was there a feeling that came with it? Ease, perhaps, or warmth, or a moment of calm?", 9),
            b(5, "Let yourself enjoy it again, just a little. It's yours to keep.", 9),
            b(15, "If it helps, imagine holding it gently, like a warm cup on a cold day.", 9),
            b(10, "You don't have to make it more than it was. Small things count.", 8),
            b(5, "Perhaps a second thing comes. Something someone did, or said. Or something you did for yourself.", 9),
            b(10, "A kind word. A message. A door held open. Someone who made things a little easier, even without knowing it.", 9),
            b(10, "Or someone you were glad to see, or hear from, even briefly.", 8),
            b(15, "It could even be a voice on the radio, or a stranger's friendly nod.", 8),
            b(15, "Or perhaps an animal, or a plant, or a place that was good to be in.", 9),
            b(5, "Picture that moment again. What was happening? How did things feel, just then?", 9),
            b(10, "Stay with that one for a moment too. Let yourself remember how it was.", 9),
            b(15, "If someone was part of it, you might picture them for a moment, and wish them well.", 9),
            b(15, "You don't have to tell anyone about it. This is just for you.", 9),
            b(15, "If a hard thing comes along with it, that's okay. Let it be there, and turn back towards the small, good thing.", 9),
            b(10, "A day can hold hard things and small good things at the same time. Both can be true.", 9),
            b(5, "Now notice something that's simply steady, right here. Whatever is holding you up. The roof overhead. The next breath, arriving on its own.", 9),
            b(5, "Take a moment to appreciate it. It's here for you, right now, while you rest.", 9),
            b(10, "These things are quietly looking after you, even when you don't notice them.", 9),
            b(10, "Even the air, coming in and going out, all by itself, all day long.", 9),
            b(15, "And the bed or chair you're resting on, which has been waiting for you all day.", 9),
            b(15, "Maybe the warmth of a blanket, or a glass of water nearby, or the simple fact that the day is done.", 9),
            b(15, "And the things that keep going quietly in the background. The lights, the water, the people who keep them running.", 9),
            b(15, "And something about yourself, too. Something you managed today, however small. Getting through it counts.", 10),
            b(10, "Maybe you were patient with someone. Maybe you rested when you needed to. Maybe you simply kept going.", 9),
            b(15, "Whatever it was, you can let yourself have it. You don't have to earn rest.", 9),
            b(15, "If being kind to yourself feels strange, that's alright. Just try it for a moment, like trying on a soft sweater.", 9),
            b(10, "Notice how it feels to remember these things. If warmth comes, let it spread. If nothing much comes, that's fine too.", 10),
            b(5, "Let the good things settle in, the way warmth slowly fills a cool room.", 10),
            b(5, "If you'd like, say a quiet thank you, out loud or in your head. To someone, to something, or to yourself.", 10),
            b(10, "However it comes out is fine. A thank you doesn't need to be grand.", 9),
            b(15, "Let the thank you go out softly, like a breath, and let it be enough.", 9),
            b(15, "You don't have to feel grateful. Just noticing is enough.", 10),
            b(15, "Breathing in, notice something good. Breathing out, let it rest.", 10),
            b(10, "Let those things rest with you as you settle for the night, like small lights, glowing softly.", 10),
            b(15, "Let your thoughts grow slow and soft, like the last light before night.", 10),
            b(10, "Tomorrow can look after itself. Tonight, you can rest.", 10),
            b(5, "Let yourself be heavy and warm, and let your mind be quiet.", 10),
            b(5, "There's nothing else to do now. Let your breath be easy.", 10),
            b(5, "Stay here as long as you like, and let sleep come when it's ready.", 15),
        )),
    )

    private val TITLES = mapOf(
        MeditationKind.WIND_DOWN to "Wind down",
        MeditationKind.BODY_SCAN to "Body scan",
        MeditationKind.BREATHING to "Slow breathing",
        MeditationKind.DRIFTING_OFF to "Drifting off",
        MeditationKind.GRATITUDE to "Gratitude",
    )

    /** Every meditation: each kind in 5, 10 and 15 minutes, in that order. */
    val ALL: List<Meditation> = MeditationKind.entries.flatMap { kind ->
        val (about, beats) = SCRIPTS.getValue(kind)
        LENGTHS.map { minutes -> build(kind, about, OPENING + beats, minutes) }
    }

    private val BY_ID = ALL.associateBy { it.id }

    fun byId(id: String?): Meditation? = id?.let { BY_ID[it] }

    /** The id for [kind] at [minutes]: "wind-down-10". */
    fun idOf(kind: MeditationKind, minutes: Int) = "${kind.name.lowercase().replace('_', '-')}-$minutes"

    /** Every different thing said, across all the meditations, in order. */
    val SAYINGS: List<String> get() = ALL.flatMap { m -> m.steps.map { it.say } }.distinct()

    /** How long a step's pacer runs, in seconds. */
    fun pacerSeconds(step: MeditationStep): Int = step.breath?.let { b -> b.rounds * (b.inSeconds + b.holdSeconds + b.outSeconds) } ?: 0

    /** How long [step] is heard in [voice], from its recording (or about how long, before it's recorded). */
    fun speakingSeconds(text: String, voice: MeditationAudio.Voice = MeditationAudio.DEFAULT): Double =
        MeditationAudio.clip(voice, text)?.seconds ?: (text.trim().split(Regex("\\s+")).count { it.isNotEmpty() } / WORDS_PER_SECOND)

    /** How long [meditation] takes in [voice]: its recordings to their end, its pacer and its quiet, in seconds. */
    fun seconds(meditation: Meditation, voice: MeditationAudio.Voice = MeditationAudio.DEFAULT): Double =
        meditation.steps.sumOf { speakingSeconds(it.say, voice) + pacerSeconds(it) + it.pauseSeconds }

    /** The steps for [minutes], with the quiet stretched or shrunk a little to land on it in the default voice. */
    private fun build(kind: MeditationKind, about: String, all: List<Beat>, minutes: Int): Meditation {
        val beats = all.filter { it.from <= minutes }
        fun pacer(b: Beat) = b.breath?.let { it.rounds * (it.inSeconds + it.holdSeconds + it.outSeconds) } ?: 0
        val fixed = beats.sumOf { speakingSeconds(it.say) + pacer(it) + (if (it.breath != null) it.pause else 0) }
        val written = beats.filter { it.breath == null }.sumOf { it.pause }.toDouble()
        val stretch = ((minutes * 60 - fixed) / written).coerceIn(STRETCH_MIN, STRETCH_MAX)
        val steps = beats.map { b ->
            val pause = if (b.breath != null) b.pause else (b.pause * stretch).roundToInt().coerceIn(MIN_PAUSE, if (b.pause > MAX_PAUSE) MAX_REST else MAX_PAUSE)
            val audio = MeditationAudio.VOICES.mapNotNull { v -> MeditationAudio.clip(v, b.say)?.let { v.id to it } }.toMap()
            MeditationStep(b.say, pause, b.breath, audio)
        }
        return Meditation(idOf(kind, minutes), TITLES.getValue(kind), about, minutes, kind, steps, MeditationAudio.VOICES.map { it.api })
    }
}
