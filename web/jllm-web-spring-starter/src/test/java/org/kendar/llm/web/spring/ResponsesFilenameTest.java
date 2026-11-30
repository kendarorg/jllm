package org.kendar.llm.web.spring;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ResponsesFilenameTest {

    @Test
    void aDownloadNameIsOnlyTheLastSegmentWithoutControlCharacters() {
        assertEquals("report.pdf", Responses.safeFilename("report.pdf"));
        assertEquals("passwd", Responses.safeFilename("../../etc/passwd"));
        assertEquals("secret.txt", Responses.safeFilename("C:\\Users\\x\\secret.txt"));
        assertEquals("ab.txt", Responses.safeFilename("a\r\nb.txt"));
        assertEquals("download", Responses.safeFilename(".."));
        assertEquals("download", Responses.safeFilename("dir/"));
        assertEquals("download", Responses.safeFilename("\n"));
    }
}
