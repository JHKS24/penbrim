package kr.penlens.ocr

import kr.penlens.domain.Region

sealed interface OcrResult {
    data class Word(val text: String, val bounds: Region)
    data class Line(val text: String, val bounds: Region, val words: List<Word> = emptyList())
    data class Block(val text: String, val bounds: Region, val lines: List<Line> = emptyList())
    data class Success(val text: String, val blocks: List<Block> = emptyList()) : OcrResult
    data object Empty : OcrResult
    data class Failure(val cause: Exception) : OcrResult
}

