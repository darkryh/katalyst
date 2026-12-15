package com.example.documents

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.Image
import java.awt.MediaTracker
import java.awt.RenderingHints
import java.awt.color.ColorSpace
import java.awt.color.ICC_ColorSpace
import java.awt.color.ICC_Profile
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.image.AffineTransformOp
import java.awt.image.BufferedImage
import java.awt.image.ByteLookupTable
import java.awt.image.ColorConvertOp
import java.awt.image.ConvolveOp
import java.awt.image.DataBuffer
import java.awt.image.Kernel
import java.awt.image.LookupOp
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.metadata.IIOMetadataNode
import javax.swing.ImageIcon

/** Compare decoded pixels, including the low bits of 16-bit samples, instead of codec headers. */
private fun digest(label: String, image: BufferedImage): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val raster = image.raster
    for (y in 0 until image.height) for (x in 0 until image.width) {
        val argb = image.getRGB(x, y)
        for (shift in 0..24 step 8) digest.update((argb ushr shift).toByte())
        for (band in 0 until raster.numBands) {
            val sample = raster.getSample(x, y, band)
            digest.update((sample ushr 8).toByte())
            digest.update(sample.toByte())
        }
    }
    return "$label ${image.width}x${image.height} ${HexFormat.of().formatHex(digest.digest())}"
}

private fun pixels(label: String, image: BufferedImage) = println(digest(label, image))

private fun pattern(type: Int) = BufferedImage(63, 47, type).apply {
    for (y in 0 until height) for (x in 0 until width) {
        val color = Color(4 * x, 5 * y, (x * y) and 255, if (colorModel.hasAlpha()) 4 * x else 255)
        setRGB(x, y, color.rgb)
    }
}

private fun BufferedImage.draw(block: Graphics2D.() -> Unit) {
    val g = createGraphics()
    try {
        g.block()
    } finally {
        g.dispose()
    }
}

private fun encode(format: String, image: BufferedImage): ByteArray =
    ByteArrayOutputStream().also { check(ImageIO.write(image, format, it)) { "No writer for $format" } }.toByteArray()

private fun decode(bytes: ByteArray) = checkNotNull(ImageIO.read(bytes.inputStream()))

private fun resize(image: BufferedImage, type: Int) = BufferedImage(17, 13, type).apply {
    draw {
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        check(drawImage(image, 0, 0, width, height, null))
    }
}

private fun sequence(format: String, frames: List<BufferedImage>): ByteArray {
    val bytes = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName(format).next()
    try {
        ImageIO.createImageOutputStream(bytes).use {
            writer.output = it
            val param = writer.defaultWriteParam.apply { progressiveMode = ImageWriteParam.MODE_DEFAULT }
            if (frames.size > 1) writer.prepareWriteSequence(null)
            for (frame in frames) {
                if (frames.size == 1) {
                    writer.write(null, IIOImage(frame, null, null), param)
                } else {
                    val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier(frame), param)
                    val name = metadata.nativeMetadataFormatName
                    val tree = metadata.getAsTree(name) as IIOMetadataNode
                    val control = tree.getElementsByTagName("GraphicControlExtension").item(0) as IIOMetadataNode
                    control.setAttribute("delayTime", "12")
                    metadata.setFromTree(name, tree)
                    writer.writeToSequence(IIOImage(frame, null, metadata), param)
                }
            }
            if (frames.size > 1) writer.endWriteSequence()
        }
    } finally {
        writer.dispose()
    }
    return bytes.toByteArray()
}

private fun animatedGif() {
    val bytes = sequence("gif", listOf(pattern(BufferedImage.TYPE_BYTE_INDEXED), pattern(BufferedImage.TYPE_BYTE_BINARY)))
    ImageIO.createImageInputStream(bytes.inputStream()).use {
        val reader = ImageIO.getImageReaders(it).next()
        try {
            reader.input = it
            check(reader.getNumImages(true) == 2)
            for (frame in 0..1) {
                val metadata = reader.getImageMetadata(frame)
                val root = metadata.getAsTree(metadata.nativeMetadataFormatName) as IIOMetadataNode
                val descriptor = root.getElementsByTagName("ImageDescriptor").item(0)
                check(descriptor.attributes.getNamedItem("interlaceFlag").nodeValue.toBoolean())
                val control = root.getElementsByTagName("GraphicControlExtension").item(0)
                check(control.attributes.getNamedItem("delayTime").nodeValue == "12")
                pixels("gif-interlaced-$frame", reader.read(frame))
            }
        } finally {
            reader.dispose()
        }
    }
}

// The JDK writes four-component JPEGs but exposes no standard CMYK color space. Supply raw
// samples to the encoder and let the reader select its own color space for the decoded pixels.
private object Cmyk : ColorSpace(TYPE_CMYK, 4) {
    override fun toRGB(value: FloatArray) = error("Expected raw CMYK samples")
    override fun fromRGB(value: FloatArray) = error("Expected raw CMYK samples")
    override fun toCIEXYZ(value: FloatArray) = error("Expected raw CMYK samples")
    override fun fromCIEXYZ(value: FloatArray) = error("Expected raw CMYK samples")
}

private fun jpeg(rgb: BufferedImage) {
    val progressive = sequence("jpg", listOf(rgb))
    check(progressive.containsMarker(0xc2))
    pixels("jpg-progressive", decode(progressive))

    val space = ICC_ColorSpace(ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB))
    val linear = ImageTypeSpecifier.createInterleaved(space, intArrayOf(0, 1, 2), DataBuffer.TYPE_BYTE, false, false)
        .createBufferedImage(rgb.width, rgb.height)
    ColorConvertOp(space, null).filter(rgb, linear)
    val profiled = encode("jpg", linear)
    check("ICC_PROFILE" in profiled.toString(Charsets.ISO_8859_1))
    pixels("jpg-icc", decode(profiled))

    val cmyk = ImageTypeSpecifier.createInterleaved(Cmyk, intArrayOf(0, 1, 2, 3), DataBuffer.TYPE_BYTE, false, false)
        .createBufferedImage(rgb.width, rgb.height)
    for (y in 0 until rgb.height) for (x in 0 until rgb.width) {
        cmyk.raster.setPixel(x, y, intArrayOf(x * 4, y * 5, 70, x + y))
    }
    val decoded = decode(encode("jpg", cmyk))
    check(decoded.colorModel.colorSpace.type == ColorSpace.TYPE_CMYK)
    pixels("jpg-cmyk", decoded)
    pixels("jpg-cmyk-scaled", resize(decoded, BufferedImage.TYPE_INT_RGB))
}

private fun ByteArray.containsMarker(marker: Int) =
    (1 until size).any { this[it - 1] == 0xff.toByte() && this[it] == marker.toByte() }

private fun drawing() {
    val canvas = pattern(BufferedImage.TYPE_INT_ARGB_PRE)
    canvas.draw {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        color = Color(0x22, 0x44, 0xcc, 180)
        fillOval(1, 3, 56, 27)
        drawLine(0, 0, 60, 45)
    }
    pixels("draw", canvas)
    val transform = AffineTransform.getScaleInstance(0.71, 0.63)
    pixels("affine", AffineTransformOp(transform, AffineTransformOp.TYPE_BILINEAR).filter(canvas, null))
    val kernel = Kernel(3, 3, FloatArray(9) { 1f / 9f })
    pixels("blur", ConvolveOp(kernel, ConvolveOp.EDGE_NO_OP, null).filter(canvas, null))
    val gray = ColorConvertOp(ColorSpace.getInstance(ColorSpace.CS_GRAY), null)
    pixels("convert", gray.filter(canvas, null))
    val invert = ByteLookupTable(0, ByteArray(256) { (255 - it).toByte() })
    pixels("lookup", LookupOp(invert, null).filter(pattern(BufferedImage.TYPE_BYTE_GRAY), null))
}

/** Draws with the fonts of the system. It runs in a request, because a Katalyst boot prepares the image for text. */
internal fun text(): List<String> {
    val canvas = BufferedImage(120, 90, BufferedImage.TYPE_INT_RGB)
    val serif = Font(Font.SERIF, Font.ITALIC, 18)
    var height = 0f
    canvas.draw {
        for (hint in listOf(RenderingHints.VALUE_TEXT_ANTIALIAS_OFF, RenderingHints.VALUE_TEXT_ANTIALIAS_ON, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)) {
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, hint)
            font = Font(Font.SANS_SERIF, Font.BOLD, 14)
            drawString("Café 25", 2, 16)
            translate(8, 12)
        }
        height = fontMetrics.getStringBounds("Ag", this).height.toFloat() + serif.getLineMetrics("Ag", fontRenderContext).height
        // Unlike drawString on plain Latin text, a layout shapes the text with HarfBuzz.
        val layout = TextLayout("AV fi \u0633\u0644\u0627\u0645", serif, fontRenderContext)
        check(layout.bounds.width > 10)
        layout.draw(this, 3f, 22f)
        fill(serif.createGlyphVector(fontRenderContext, "Outline").getOutline(3f, 44f))
    }
    return listOf("height $height", digest("text", canvas))
}

/** Shapes that reach the span, polygon, clip and XOR loops, on the surfaces that have their own loops. */
private fun shapes(type: Int) {
    val canvas = pattern(type)
    canvas.draw {
        fillPolygon(intArrayOf(2, 30, 14), intArrayOf(2, 8, 40), 3)
        drawPolyline(intArrayOf(5, 22, 60), intArrayOf(44, 10, 30), 3)
        drawRect(8, 8, 30, 20)
        draw(Path2D.Float().apply { moveTo(3f, 3f); curveTo(20f, 60f, 40f, -20f, 60f, 40f) })
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        clip(Ellipse2D.Float(10f, 5f, 40f, 35f))
        paint = GradientPaint(0f, 0f, Color.RED, 60f, 40f, Color(0, 255, 0, 120))
        fill(Rectangle2D.Float(5.5f, 5.5f, 50f, 30f))
        rotate(0.3, 30.0, 20.0)
        drawImage(pattern(BufferedImage.TYPE_BYTE_INDEXED), 12, 6, 30, 20, null)
        composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.4f)
        fillRect(20, 10, 12, 12)
        composite = AlphaComposite.SrcOver
        setXORMode(Color.BLUE)
        fillRect(15, 15, 20, 10)
    }
    pixels("shapes-$type", canvas)
}

/** The older AWT image path: getScaledInstance and Toolkit decode through native code of their own. */
private fun toolkit() {
    val rgb = pattern(BufferedImage.TYPE_INT_RGB)
    val smooth = rgb.getScaledInstance(19, 11, Image.SCALE_SMOOTH)
    val copy = BufferedImage(19, 11, BufferedImage.TYPE_INT_RGB)
    copy.draw { drawImage(ImageIcon(smooth).image, 0, 0, null) }
    pixels("smooth", copy)
    for (format in listOf("jpg", "gif", "png")) {
        val icon = ImageIcon(encode(format, rgb))
        check(icon.imageLoadStatus == MediaTracker.COMPLETE)
        val drawn = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_RGB)
        drawn.draw { drawImage(icon.image, 0, 0, null) }
        pixels("toolkit-$format", drawn)
    }
}

/** Uploads are often broken. A handler that catches the JVM's exception must catch the same one in the image. */
private fun broken() {
    val rgb = pattern(BufferedImage.TYPE_INT_RGB)
    for (format in listOf("jpg", "png", "gif", "bmp", "tiff")) {
        val bytes = encode(format, rgb)
        for (size in listOf(2, 30, 200, bytes.size * 2 / 3)) {
            println("broken-$format-$size " + outcome { decode(bytes.copyOf(size)) })
        }
        for (position in listOf(12, 25, 40, bytes.size / 2)) {
            println("broken-$format-at-$position " + outcome { decode(bytes.copyOf().also { it.fill(0x7f, position, position + 4) }) })
        }
    }
    println("broken-profile " + outcome { ICC_Profile.getInstance(ByteArray(200)) })
    val profile = ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB).data
    // Without its red primary the profile still loads, but no conversion can be built from it.
    val red = profile.toString(Charsets.ISO_8859_1).indexOf("rXYZ")
    profile.fill('?'.code.toByte(), red, red + 4)
    println("broken-conversion " + outcome { ColorConvertOp(ICC_ColorSpace(ICC_Profile.getInstance(profile)), null).filter(rgb, null) })
}

private fun outcome(block: () -> Any?): String =
    try {
        block().let { "accepted" }
    } catch (error: Exception) {
        generateSequence<Throwable>(error) { it.cause }.joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" }
    }

/** Copies an upload into its own format, and reports what the decoder repaired. */
private fun rewrite() {
    val bytes = encode("jpg", pattern(BufferedImage.TYPE_INT_RGB))
    for (input in listOf(bytes, bytes.copyOf(bytes.size * 2 / 3))) ImageIO.createImageInputStream(input.inputStream()).use {
        val reader = ImageIO.getImageReaders(it).next()
        reader.addIIOReadWarningListener { _, warning -> println("rewrite-warning $warning") }
        reader.input = it
        val writer = checkNotNull(ImageIO.getImageWriter(reader))
        println("rewrite ${reader.formatName} with ${writer.javaClass.simpleName}")
        pixels("rewrite", reader.read(0))
        writer.dispose()
        reader.dispose()
    }
}

/** Exercise the JDK codecs and headless Java2D on varied synthetic rasters. */
fun images() {
    val rgb = pattern(BufferedImage.TYPE_INT_RGB)
    for (format in listOf("jpg", "png", "gif", "bmp", "tiff", "wbmp")) {
        val source = when (format) {
            "png" -> pattern(BufferedImage.TYPE_4BYTE_ABGR)
            "wbmp" -> pattern(BufferedImage.TYPE_BYTE_BINARY)
            else -> rgb
        }
        val bytes = encode(format, source)
        if (format == "jpg") check(bytes.containsMarker(0xc0))
        val decoded = decode(bytes)
        check(decoded.width == source.width && decoded.height == source.height)
        if (format == "png") check(decoded.colorModel.hasAlpha())
        pixels(format, decoded)
        val small = resize(decoded, source.type)
        pixels("$format-scaled", decode(encode(format, small)))
    }
    val gray = pattern(BufferedImage.TYPE_BYTE_GRAY)
    pixels("jpg-gray", decode(encode("jpg", gray)))
    val sixteen = pattern(BufferedImage.TYPE_USHORT_GRAY)
    for (format in listOf("png", "tiff")) {
        val decoded = decode(encode(format, sixteen))
        check(decoded.sampleModel.getSampleSize(0) == 16)
        pixels("$format-gray16", decoded)
    }
    pixels("rgb565", resize(pattern(BufferedImage.TYPE_USHORT_565_RGB), BufferedImage.TYPE_3BYTE_BGR))
    jpeg(rgb)
    animatedGif()
    drawing()
    listOf(
        BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_3BYTE_BGR, BufferedImage.TYPE_4BYTE_ABGR,
        BufferedImage.TYPE_USHORT_565_RGB, BufferedImage.TYPE_BYTE_GRAY, BufferedImage.TYPE_USHORT_GRAY,
        BufferedImage.TYPE_BYTE_INDEXED, BufferedImage.TYPE_BYTE_BINARY,
    ).forEach(::shapes)
    toolkit()
    rewrite()
    broken()
}
