// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDFormContentStream;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDInlineImage;
import org.apache.pdfbox.util.Matrix;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.xslf.usermodel.SlideLayout;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Small documents of every ingested format, built in memory for the extraction tests. */
final class TestDocuments {
    private static final float FONT_SIZE = 12;
    private static final float LINE_HEIGHT = 14;
    private static final float LEFT_MARGIN = 72;
    private static final float FIRST_LINE_Y = 720;
    static final String PASSWORD = "secret";
    static final String EXCEL_DEFAULT_PASSWORD = "VelvetSweatshop";

    private TestDocuments() {
    }

    /** A PDF with one Letter-sized page per text, each line of a text on its own line of the page. */
    static byte[] pdf(String... pageTexts) {
        return pdf(PDRectangle.LETTER, (document, page) -> {
        }, pageTexts);
    }

    /** A one-page PDF that the user password opens, with an owner password that forbids copying and printing its content. */
    static byte[] encryptedPdf(String userPassword, String text) {
        try (var document = Loader.loadPDF(pdf(text)); var output = new ByteArrayOutputStream()) {
            var permissions = new AccessPermission();
            permissions.setCanExtractContent(false);
            permissions.setCanPrint(false);
            var policy = new StandardProtectionPolicy("owner-%s".formatted(PASSWORD), userPassword, permissions);
            policy.setEncryptionKeyLength(256);
            document.protect(policy);
            document.save(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A one-page PDF of the given size in points, with the text near its top. */
    static byte[] pdfOfSize(float width, float height, String text) {
        return pdf(new PDRectangle(width, height), (document, page) -> {
        }, text);
    }

    /** A PDF whose single page carries the text, an image drawn inside a form XObject and, after it, an inline image. */
    static byte[] pdfWithFormAndInlineImages(String text) {
        return pdf(PDRectangle.LETTER, (document, page) -> {
            try (var content = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, false)) {
                var form = new PDFormXObject(document);
                form.setBBox(new PDRectangle(80, 40));
                form.setResources(new PDResources());
                try (var formContent = new PDFormContentStream(form)) {
                    formContent.drawImage(LosslessFactory.createFromImage(document, solidImage(80, 40, Color.WHITE)), 0, 0, 80, 40);
                }
                content.saveGraphicsState();
                content.transform(Matrix.getTranslateInstance(LEFT_MARGIN, 400));
                content.drawForm(form);
                content.restoreGraphicsState();
                var parameters = new COSDictionary();
                parameters.setInt(COSName.W, 8);
                parameters.setInt(COSName.H, 8);
                parameters.setInt(COSName.BPC, 8);
                parameters.setItem(COSName.CS, COSName.RGB);
                var pixels = new byte[8 * 8 * 3];
                Arrays.fill(pixels, (byte) 0x80);
                content.drawImage(new PDInlineImage(parameters, pixels, null), LEFT_MARGIN, 300, 80, 80);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, text);
    }

    /** A PDF whose single page carries the text and, below it, the given number of separately stored copies of one image. */
    static byte[] pdfWithEmbeddedImages(String text, int imageCopies, int declaredSide) {
        return pdf(PDRectangle.LETTER, (document, page) -> {
            try (var content = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, false)) {
                for (var copy = 0; copy < imageCopies; copy++) {
                    var image = LosslessFactory.createFromImage(document, solidImage(80, 40, Color.WHITE));
                    content.drawImage(image, LEFT_MARGIN, 400 - 60 * copy, 80, 40);
                    if (declaredSide > 0) {
                        image.getCOSObject().setInt(COSName.WIDTH, declaredSide);
                        image.getCOSObject().setInt(COSName.HEIGHT, declaredSide);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, text);
    }

    /** A PDF whose single page carries the text and an image whose stream data no decoder can read. */
    static byte[] pdfWithUndecodableImage(String text) {
        return pdf(PDRectangle.LETTER, (document, page) -> {
            try (var content = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, false)) {
                var image = PDImageXObject.createFromByteArray(document, jpegBytes(solidImage(8, 8, Color.WHITE)), "broken.jpg");
                try (var data = image.getCOSObject().createRawOutputStream()) {
                    data.write("not a JPEG stream".getBytes(US_ASCII));
                }
                content.drawImage(image, LEFT_MARGIN, 400, 80, 40);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, text);
    }

    private static byte[] pdf(PDRectangle pageSize, BiConsumer<PDDocument, PDPage> decorator, String... pageTexts) {
        try (var document = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (var text : pageTexts) {
                var page = new PDPage(pageSize);
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    var lineY = Math.min(FIRST_LINE_Y, pageSize.getHeight() - LEFT_MARGIN);
                    for (var line : text.split("\n")) {
                        content.beginText();
                        content.setFont(font, FONT_SIZE);
                        content.newLineAtOffset(LEFT_MARGIN, lineY);
                        content.showText(line);
                        content.endText();
                        lineY -= LINE_HEIGHT;
                    }
                }
                decorator.accept(document, page);
            }
            var output = new ByteArrayOutputStream();
            document.save(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A one-page PDF whose only content is a text field with a black appearance stream. */
    static byte[] filledFormPdf() {
        var appearance = "0 0 0 rg 0 0 200 50 re f";
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R] >> >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Annots [4 0 R] >>",
                "<< /Type /Annot /Subtype /Widget /FT /Tx /T (name) /V (value) /Rect [50 50 250 100] /F 4 /P 3 0 R /AP << /N 5 0 R >> >>",
                "<< /Type /XObject /Subtype /Form /BBox [0 0 200 50] /Length %d >>\nstream\n%s\nendstream"
                        .formatted(appearance.length(), appearance)
        };
        return rawPdf(objects);
    }

    /** A one-page PDF with a filled-in text field that has no appearance stream, only a default appearance. */
    static byte[] formPdfWithoutAppearance() {
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R] /DR << /Font << /Helv 5 0 R >> >> >> >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Annots [4 0 R] >>",
                "<< /Type /Annot /Subtype /Widget /FT /Tx /T (name) /V (WWWWWWWW) /DA (/Helv 30 Tf 0 g) /Rect [20 50 280 100] /P 3 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>"
        };
        return rawPdf(objects);
    }

    /** A one-page PDF with native text, an empty visible signature field and a filled-in text field whose font exists nowhere. */
    static byte[] formPdfWithFieldsThatCannotBeDrawn() {
        var content = "BT /F1 12 Tf 20 200 Td (Form text that is long enough to need no OCR.) Tj ET";
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R 5 0 R] >> >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Annots [4 0 R 5 0 R] /Contents 6 0 R /Resources 8 0 R >>",
                "<< /Type /Annot /Subtype /Widget /FT /Sig /T (signature) /Rect [20 20 120 60] /F 4 /P 3 0 R >>",
                "<< /Type /Annot /Subtype /Widget /FT /Tx /T (nodefault) /V (value) /DA (/Missing 12 Tf 0 g) /Rect [150 20 280 60] /F 4 /P 3 0 R >>",
                "<< /Length %d >>\nstream\n%s\nendstream".formatted(content.length(), content),
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
                "<< /Font << /F1 7 0 R >> >>"
        };
        return rawPdf(objects);
    }

    /** A one-page PDF with a filled-in text field whose default appearance names a font the form's resources lack. */
    static byte[] formPdfWithoutAppearanceOrFontResources() {
        String[] objects = {
                "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R] >> >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Annots [4 0 R] >>",
                "<< /Type /Annot /Subtype /Widget /FT /Tx /T (name) /V (WWWWWWWW) /DA (/Helv 30 Tf 0 g) /Rect [20 50 280 100] /P 3 0 R >>"
        };
        return rawPdf(objects);
    }

    /** A PDF whose page tree announces a page it does not hold. */
    static byte[] pdfWithMissingPage() {
        return rawPdf(new String[]{"<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [] /Count 1 >>"});
    }

    private static byte[] rawPdf(String[] objects) {
        var content = new StringBuilder("%PDF-1.7\n");
        var offsets = new int[objects.length];
        for (var index = 0; index < objects.length; index++) {
            offsets[index] = content.length();
            content.append("%d 0 obj\n%s\nendobj\n".formatted(index + 1, objects[index]));
        }
        var xrefOffset = content.length();
        content.append("xref\n0 %d\n0000000000 65535 f \n".formatted(objects.length + 1));
        for (var offset : offsets) {
            content.append("%010d 00000 n \n".formatted(offset));
        }
        content.append("trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n".formatted(objects.length + 1, xrefOffset));
        return content.toString().getBytes(US_ASCII);
    }

    static BufferedImage solidImage(int width, int height, Color color) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    /** Black text lines on a white image, large enough for OCR to read. */
    static BufferedImage textImage(String... lines) {
        var image = solidImage(900, 120 * lines.length + 60, Color.WHITE);
        var graphics = image.createGraphics();
        graphics.setColor(Color.BLACK);
        graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 64));
        for (var index = 0; index < lines.length; index++) {
            graphics.drawString(lines[index], 40, 100 + 120 * index);
        }
        graphics.dispose();
        return image;
    }

    static byte[] imageBytes(BufferedImage image, String format) {
        var output = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, format, output)) {
                throw new IllegalStateException("No writer for %s".formatted(format));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return output.toByteArray();
    }

    static byte[] jpegBytes(BufferedImage image) {
        return imageBytes(image, "jpeg");
    }

    /** A JPEG of the image whose EXIF orientation says that it must be turned before display. */
    static byte[] jpegWithExifOrientation(BufferedImage image, int orientation) {
        var jpeg = jpegBytes(image);
        byte[] tiff = {'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 0x01, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0, 0, 0, 0, 0};
        var exifHeader = "Exif\0\0".getBytes(US_ASCII);
        var segmentLength = 2 + exifHeader.length + tiff.length;
        var output = new ByteArrayOutputStream();
        output.write(jpeg, 0, 2);
        output.write(0xFF);
        output.write(0xE1);
        output.write(segmentLength >> 8);
        output.write(segmentLength & 0xFF);
        output.writeBytes(exifHeader);
        output.writeBytes(tiff);
        output.write(jpeg, 2, jpeg.length - 2);
        return output.toByteArray();
    }

    /** A PNG whose header declares the given size over the pixels of a tiny image, as a decompression bomb does. */
    static byte[] pngDeclaringSize(int width, int height) {
        var png = imageBytes(solidImage(1, 1, Color.WHITE), "png");
        var headerData = 16;
        writeInt(png, headerData, width);
        writeInt(png, headerData + 4, height);
        var crc = new CRC32();
        crc.update(png, 12, 17);
        writeInt(png, 29, (int) crc.getValue());
        return png;
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    /** An animated GIF with one white and one black frame. */
    /** An image of the format with a white and then a black frame. */
    static byte[] twoFrameImage(String format) {
        var writer = ImageIO.getImageWritersByFormatName(format).next();
        var output = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(output)) {
            writer.setOutput(stream);
            writer.prepareWriteSequence(null);
            for (var color : new Color[]{Color.WHITE, Color.BLACK}) {
                var frame = solidImage(20, 20, color);
                var metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(frame), null);
                writer.writeToSequence(new IIOImage(frame, null, metadata), null);
            }
            writer.endWriteSequence();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            writer.dispose();
        }
        return output.toByteArray();
    }

    static byte[] docx(String... paragraphs) {
        try (var document = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            for (var paragraph : paragraphs) {
                document.createParagraph().createRun().setText(paragraph);
            }
            document.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] pptx(String... slideTitles) {
        try (var presentation = new XMLSlideShow(); var output = new ByteArrayOutputStream()) {
            var layout = presentation.getSlideMasters().getFirst().getLayout(SlideLayout.TITLE_ONLY);
            for (var title : slideTitles) {
                presentation.createSlide(layout).getPlaceholder(0).setText(title);
            }
            presentation.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The OOXML file encrypted with the password as Office encrypts it: an OLE2 container holding the encrypted package. */
    static byte[] encryptedOoxml(byte[] ooxml) {
        try (var fileSystem = new POIFSFileSystem(); var output = new ByteArrayOutputStream()) {
            var encryptor = new EncryptionInfo(EncryptionMode.agile).getEncryptor();
            encryptor.confirmPassword(PASSWORD);
            try (var stream = encryptor.getDataStream(fileSystem)) {
                stream.write(ooxml);
            }
            fileSystem.writeFilesystem(output);
            return output.toByteArray();
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A one-sheet XLS workbook, encrypted with the password unless it is {@code null}. */
    static byte[] xls(String password) {
        try (var workbook = new HSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            workbook.createSheet("Limits").createRow(0).createCell(0).setCellValue("Per diem");
            if (password != null) {
                workbook.setOutputPassword(password.toCharArray());
            }
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A one-slide PPT presentation, encrypted with the password unless it is {@code null}. */
    static byte[] ppt(String password) {
        try (var slideShow = new HSLFSlideShow(); var output = new ByteArrayOutputStream()) {
            slideShow.createSlide();
            if (password != null) {
                slideShow.setOutputPassword(password.toCharArray());
            }
            slideShow.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The checked-in one-line DOC document (no Java library writes a new one), encrypted with the password unless it is {@code null}. */
    static byte[] doc(String password) {
        try (var input = TestDocuments.class.getResourceAsStream("legacy.doc"); var output = new ByteArrayOutputStream()) {
            var document = new HWPFDocument(input);
            if (password != null) {
                document.setOutputPassword(password.toCharArray());
            }
            document.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An OLE2 container holding only a stream of the name, with a few bytes. */
    static byte[] ole2ContainerWith(String streamName) {
        try (var fileSystem = new POIFSFileSystem(); var output = new ByteArrayOutputStream()) {
            fileSystem.createDocument(new ByteArrayInputStream(new byte[]{1, 2, 3, 4}), streamName);
            fileSystem.writeFilesystem(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An OpenDocument archive whose manifest lists its content, with the encryption data of a password-protected file when asked. */
    static byte[] openDocument(boolean isEncrypted) {
        var encryption = isEncrypted ? """
                <manifest:encryption-data manifest:checksum-type="SHA1/1K" manifest:checksum="AAAA">\
                <manifest:algorithm manifest:algorithm-name="Blowfish CFB" manifest:initialisation-vector="AAAA"/>\
                </manifest:encryption-data>""" : "";
        var manifest = """
                <?xml version="1.0" encoding="UTF-8"?>
                <manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0" manifest:version="1.2">\
                <manifest:file-entry manifest:full-path="/" manifest:media-type="application/vnd.oasis.opendocument.text"/>\
                <manifest:file-entry manifest:full-path="content.xml" manifest:media-type="text/xml">%s</manifest:file-entry>\
                </manifest:manifest>""".formatted(encryption);
        var output = new ByteArrayOutputStream();
        try (var archive = new ZipOutputStream(output)) {
            archive.putNextEntry(new ZipEntry("mimetype"));
            archive.write("application/vnd.oasis.opendocument.text".getBytes(US_ASCII));
            archive.putNextEntry(new ZipEntry("META-INF/manifest.xml"));
            archive.write(manifest.getBytes(UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return output.toByteArray();
    }
}
