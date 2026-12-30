package cn.duoshelf.incomingfixture;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Tiny, original offline EPUB 3 and WordprocessingML fixtures. No external relationships or scripts. */
final class BookSamples {
    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";
    private static final String HTML = "<html xmlns=\"http://www.w3.org/1999/xhtml\" "
            + "xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"zh-Hans\" lang=\"zh-Hans\">";

    private static void part(ZipOutputStream zip, String path, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        ZipEntry entry = new ZipEntry(path);
        entry.setTime(1704067200000L);
        if ("mimetype".equals(path)) {
            CRC32 crc = new CRC32();
            crc.update(bytes);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bytes.length);
            entry.setCompressedSize(bytes.length);
            entry.setCrc(crc.getValue());
        }
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    static void epub(OutputStream destination) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(destination)) {
            part(zip, "mimetype", "application/epub+zip");
            part(zip, "META-INF/container.xml", XML
                    + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"EPUB/package.opf\" media-type=\"application/oebps-package+xml\"/>"
                    + "</rootfiles></container>");
            part(zip, "EPUB/package.opf", XML
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"uid\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                    + "<dc:identifier id=\"uid\">urn:uuid:46c59355-570d-4330-8139-a50185c527c2</dc:identifier>"
                    + "<dc:title>玉兰小集</dc:title><dc:language>zh-Hans</dc:language>"
                    + "<dc:creator>DuoShelf QA</dc:creator><meta property=\"dcterms:modified\">2024-01-01T00:00:00Z</meta>"
                    + "</metadata><manifest>"
                    + "<item id=\"nav\" href=\"toc.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                    + "<item id=\"story\" href=\"story.xhtml\" media-type=\"application/xhtml+xml\"/>"
                    + "</manifest><spine><itemref idref=\"story\"/></spine></package>");
            part(zip, "EPUB/toc.xhtml", XML + HTML
                    + "<head><title>目录</title></head><body><nav epub:type=\"toc\"><h1>目录</h1>"
                    + "<ol><li><a href=\"story.xhtml\">清晨的花瓣</a></li></ol></nav></body></html>");
            part(zip, "EPUB/story.xhtml", XML + HTML
                    + "<head><title>清晨的花瓣</title></head><body><h1>清晨的花瓣</h1>"
                    + "<p>风吹过小院，一片玉兰花瓣落在书页上。</p><p>DuoShelf-EPUB-642</p></body></html>");
        }
    }

    static void docx(OutputStream destination) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(destination)) {
            part(zip, "[Content_Types].xml", XML
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>");
            part(zip, "_rels/.rels", XML
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" "
                    + "Target=\"word/document.xml\"/></Relationships>");
            part(zip, "word/document.xml", XML
                    + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
                    + "<w:p><w:r><w:t>玉兰观察记录</w:t></w:r></w:p>"
                    + "<w:p><w:r><w:t>树梢有三朵新开的白花。</w:t></w:r></w:p>"
                    + "<w:p><w:r><w:t>DuoShelf-DOCX-853</w:t></w:r></w:p>"
                    + "<w:sectPr/></w:body></w:document>");
        }
    }
}
