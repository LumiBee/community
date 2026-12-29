package com.lumibee.hive.tools;

import cn.hutool.core.io.FileUtil;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Paragraph;
import com.lumibee.hive.constant.FileConstant;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

public class PDFGenerationTool {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".pdf");
    private static final int MAX_CONTENT_LENGTH = 100_000;

    @Tool(description = "Generate a PDF file inside the current user's isolated sandbox", returnDirect = true)
    public String generatePDF(
            @ToolParam(description = "Name of the PDF file to save (must end with .pdf)") String fileName,
            @ToolParam(description = "Content to be included in the PDF") String content) {
        if (content != null && content.length() > MAX_CONTENT_LENGTH) {
            return "Error generating PDF: content exceeds maximum allowed length";
        }
        Path baseDir = Paths.get(FileConstant.FILE_SAVE_DIR, "pdf");
        try {
            Long userId = AgentUserContext.getCurrentUserId();
            Path userDir = ToolSecurityUtil.resolveUserSandboxDir(baseDir, userId);
            Path target = ToolSecurityUtil.resolveSafeChildPath(userDir, fileName, ALLOWED_EXTENSIONS);
            FileUtil.mkParentDirs(target.toFile());
            try (PdfWriter writer = new PdfWriter(target.toFile());
                 PdfDocument pdf = new PdfDocument(writer);
                 Document document = new Document(pdf)) {
                PdfFont font = PdfFontFactory.createFont("STSongStd-Light", "UniGB-UCS2-H");
                document.setFont(font);
                document.add(new Paragraph(content == null ? "" : content));
            }
            return "PDF generated successfully to: " + target.getFileName();
        } catch (Exception e) {
            return "Error generating PDF: " + e.getMessage();
        }
    }
}
