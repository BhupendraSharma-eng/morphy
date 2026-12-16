package bhupendra.morphy.agent

import bhupendra.morphy.core.catalog.CatalogPresentation
import bhupendra.morphy.core.catalog.CatalogTone
import bhupendra.morphy.core.catalog.DemoItem
import bhupendra.morphy.core.catalog.LOOKUP_PROGRESS
import bhupendra.morphy.core.catalog.demoPhrase
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.FormSpec
import bhupendra.morphy.core.surface.Item
import bhupendra.morphy.core.surface.Option
import bhupendra.morphy.core.surface.Surface
import bhupendra.morphy.core.surface.Tone

/** Consent is a real form tap. Cancel submits null; Allow submits the form. Neither one starts the lookup by itself. */
internal fun consentSurface(item: DemoItem) = Surface(
    title = "Allow this lookup?",
    tone = Tone.Primary,
    blocks = listOf(
        Block.Text(
            "I'll read the return deadline for ${item.name} from the Morphy display fixture. " +
                "The answer stays on this phone — it isn't sent to an AI.",
        ),
        Block.ListBlock(listOf(
            Item("Which app", "Morphy display fixture"),
            Item("What can change", "Nothing. Read only."),
            Item("How to stop", "Stop, or Cancel."),
        )),
    ),
    form = FormSpec(submitLabel = "Allow this lookup", cancelLabel = "Cancel"),
)

internal fun clarifySurface(question: String, options: List<DemoItem>) = Surface(
    title = "Which demo item?",
    tone = Tone.Neutral,
    blocks = listOf(
        Block.Text(question),
        Block.Chips(options.map { Option(it.name, Action.Say(demoPhrase(it.name))) }),
    ),
)

internal fun progressSurface(id: String, item: DemoItem) = Surface(
    id = id,
    title = LOOKUP_PROGRESS,
    tone = Tone.Primary,
    blocks = listOf(
        Block.Text("${item.name} · ${item.sku}"),
        Block.ListBlock(listOf(
            Item("Which app", "Morphy display fixture"),
            Item("What can change", "Nothing. Read only."),
            Item("How to stop", "Stop."),
        )),
    ),
)

internal fun resultSurface(id: String, sku: String, shown: CatalogPresentation) = Surface(
    id = id,
    title = shown.title,
    tone = when (shown.tone) {
        CatalogTone.Success -> Tone.Primary
        CatalogTone.Neutral -> Tone.Neutral
        CatalogTone.Failure -> Tone.Error
    },
    blocks = buildList {
        if (shown.item.isNotBlank()) add(Block.Text(shown.item))
        add(Block.ListBlock(buildList {
            add(Item("Which app", "Morphy display fixture"))
            add(Item("What can change", "Nothing. Read only."))
            add(Item("Catalog id", sku))
            shown.retrieved?.let { add(Item("Retrieved", it)) }
        }))
        if (shown.note.isNotBlank()) add(Block.Text(shown.note))
        shown.retryPhrase?.let { add(Block.Chips(listOf(Option("Try again", Action.Say(it))))) }
    },
)
