package com.example.documents

import com.vladsch.flexmark.docx.converter.DocxRenderer
import com.vladsch.flexmark.parser.Parser
import jakarta.xml.bind.JAXBElement
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.docx4j.openpackaging.packages.WordprocessingMLPackage
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream

fun spreadsheet() {
    val file = ByteArrayOutputStream()
    XSSFWorkbook().use { book ->
        val row = book.createSheet("Cost").createRow(0)
        row.createCell(0).setCellValue(7.0)
        row.createCell(1).setCellValue(6.0)
        row.createCell(2).apply {
            cellFormula = "A1*B1"
            cellStyle = book.createCellStyle().apply { setFont(book.createFont().apply { bold = true }) }
        }
        book.write(file)
    }
    XSSFWorkbook(file.toByteArray().inputStream()).use { book ->
        val cell = book.getSheet("Cost").getRow(0).getCell(2)
        val value = book.creationHelper.createFormulaEvaluator().evaluate(cell).numberValue
        println("${cell.cellFormula} = $value, bold ${cell.cellStyle.font.bold}")
    }
}

fun word() {
    val file = ByteArrayOutputStream()
    XWPFDocument().use { document ->
        document.createParagraph().createRun().apply { isBold = true; color = "AA2233"; setText("Ocean") }
        document.createTable(1, 1).getRow(0).getCell(0).text = "Report"
        document.write(file)
    }
    XWPFDocument(file.toByteArray().inputStream()).use { document ->
        val run = document.paragraphs.first().runs.first()
        println("${run.getText(0)} ${run.color} bold ${run.isBold}, table ${document.tables.first().getRow(0).getCell(0).text}")
    }
}

fun markdown() {
    val word = WordprocessingMLPackage.createPackage()
    DocxRenderer.builder().build().render(Parser.builder().build().parse("# Dispatch\n\nA **priority** package.\n\n- one\n- two"), word)
    val file = ByteArrayOutputStream().also(word::save)
    val content = WordprocessingMLPackage.load(file.toByteArray().inputStream()).mainDocumentPart
    println(content.content.joinToString(" | ") { if (it is JAXBElement<*>) it.name.localPart else it.toString() })
    println(content.xml.contains("<w:b"))
}

/** Fonts, images and rendering use the JDK's native graphics code. GraalVM supports it on Linux. */
fun pdf() {
    val file = ByteArrayOutputStream()
    PDDocument().use { document ->
        val page = PDPage().also(document::addPage)
        // PDFBox ships this font.
        val embedded = PDFRenderer::class.java.getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")
            .use { PDType0Font.load(document, it) }
        val square = BufferedImage(12, 12, BufferedImage.TYPE_INT_RGB)
        for (x in 0..11) for (y in 0..11) square.setRGB(x, y, 0xff0000)
        PDPageContentStream(document, page).use { stream ->
            stream.beginText()
            stream.setFont(embedded, 16f)
            stream.newLineAtOffset(50f, 700f)
            stream.showText("Café Quito")
            stream.setFont(PDType1Font(FontName.HELVETICA), 12f)
            stream.newLineAtOffset(0f, -24f)
            stream.showText("Standard text")
            stream.endText()
            stream.drawImage(LosslessFactory.createFromImage(document, square), 50f, 500f, 60f, 60f)
        }
        document.save(file)
    }
    Loader.loadPDF(file.toByteArray()).use { document ->
        println(PDFTextStripper().getText(document).trim())
        val image = PDFRenderer(document).renderImageWithDPI(0, 72f)
        val ink = (50..200).any { x -> (72..96).any { y -> image.getRGB(x, y) and 0xffffff != 0xffffff } }
        println("${image.width}x${image.height}, image ${"%x".format(image.getRGB(80, 260))}, text drawn $ink")
    }
}
