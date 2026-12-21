package kr.penlens.ui

import android.content.Context
import kr.penlens.R
import kr.penlens.domain.Brush
import kr.penlens.render.PaperTemplate

internal fun Context.brushName(brush: Brush) = getString(when (brush) {
    Brush.BALLPOINT -> R.string.ui_brush_ball
    Brush.FOUNTAIN -> R.string.ui_brush_fountain
    Brush.PENCIL -> R.string.ui_brush_pencil
    Brush.BRUSH -> R.string.ui_brush_brush
    Brush.CALLIGRAPHY -> R.string.ui_brush_calligraphy
})

internal fun Context.templateName(template: PaperTemplate) = getString(when (template) {
    PaperTemplate.PLAIN -> R.string.paper_plain
    PaperTemplate.RULED -> R.string.paper_ruled
    PaperTemplate.RULED_NARROW -> R.string.paper_ruled_narrow
    PaperTemplate.RULED_WIDE -> R.string.paper_ruled_wide
    PaperTemplate.GRID -> R.string.paper_grid
    PaperTemplate.GRID_NARROW -> R.string.paper_grid_narrow
    PaperTemplate.GRID_WIDE -> R.string.paper_grid_wide
    PaperTemplate.DOT -> R.string.paper_dot
    PaperTemplate.DOT_NARROW -> R.string.paper_dot_narrow
    PaperTemplate.DOT_WIDE -> R.string.paper_dot_wide
    PaperTemplate.OXFORD -> R.string.paper_oxford
    PaperTemplate.CORNELL -> R.string.paper_cornell
    PaperTemplate.MUSIC -> R.string.paper_music
    PaperTemplate.CHECKLIST -> R.string.paper_checklist
    PaperTemplate.WEEKLY -> R.string.paper_weekly
    PaperTemplate.MONTHLY -> R.string.paper_monthly
})
