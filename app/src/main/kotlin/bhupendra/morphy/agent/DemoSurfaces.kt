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
        Block.Text("**${item.name}** · return deadline. I'll read it here, and the answer stays on this phone."),
        Block.ListBlock(listOf(demoDetails())),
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
        Block.Text("**${item.name}** · return deadline"),
        Block.ListBlock(listOf(demoDetails(sku = item.sku))),
    ),
)

/**
 * The title is the answer, or an honest miss. This file never invents a date: a retrieval stamp is shown
 * under Details only after the host verified one. Item and purpose sit above that row; retry stays with them.
 */
internal fun resultSurface(id: String, sku: String, shown: CatalogPresentation) = Surface(
    id = id,
    title = shown.title,
    tone = when (shown.tone) {
        CatalogTone.Success -> Tone.Primary
        CatalogTone.Neutral -> Tone.Neutral
        CatalogTone.Failure -> Tone.Error
    },
    blocks = buildList {
        if (shown.item.isNotBlank()) add(Block.Text("**${shown.item}** · return deadline"))
        shown.retryPhrase?.let { add(Block.Chips(listOf(Option("Try again", Action.Say(it))))) }
        add(Block.ListBlock(listOf(demoDetails(
            sku = sku,
            retrieved = shown.retrieved?.takeIf { shown.verified && it.isNotBlank() },
            note = shown.note,
        ))))
    },
)

/** App, read-only, catalog id, and the explanation. One row, so it does not push the answer off screen. */
private fun demoDetails(sku: String? = null, retrieved: String? = null, note: String? = null) = Item(
    title = "Details",
    subtitle = listOfNotNull(
        "Morphy display fixture",
        "Read only",
        sku?.let { "Catalog id $it" },
        retrieved?.let { "Retrieved $it" },
        note?.takeIf { it.isNotBlank() },
    ).joinToString(" · "),
)
