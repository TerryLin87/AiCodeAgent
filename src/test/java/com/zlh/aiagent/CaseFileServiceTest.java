package com.zlh.aiagent;

import com.zlh.aiagent.data.entity.law.CaseFile;
import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.jpa.law.CaseFileRepository;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.service.law.CaseFileService;
import com.zlh.aiagent.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 案卷文件单测：扩展名限制、落盘、删除与跨案件保护。
 */
@ExtendWith(MockitoExtension.class)
class CaseFileServiceTest {

    @Mock
    private CaseFileRepository fileRepository;

    @Mock
    private CaseInfoRepository caseRepository;

    @InjectMocks
    private CaseFileService service;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "fileDir", tempDir.toString());
        UserContext.set(1L, "tester", "ADMIN", "default");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void 上传_不支持扩展名拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        MockMultipartFile file = new MockMultipartFile(
                "file", "evidence.exe", "application/octet-stream", new byte[]{1});

        assertThrows(IllegalArgumentException.class,
                () -> service.upload(1L, file, "EVIDENCE", null, "张三"));
        verify(fileRepository, never()).save(any());
    }

    @Test
    void 上传_落盘并保存元数据() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(fileRepository.save(any(CaseFile.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        MockMultipartFile file = new MockMultipartFile(
                "file", "证据清单.pdf", "application/pdf", "content".getBytes());

        CaseFile saved = service.upload(1L, file, "evidence", " 首批证据 ", "张三");

        assertEquals("证据清单.pdf", saved.getOriginalName());
        assertEquals("EVIDENCE", saved.getCategory());
        assertEquals("application/pdf", saved.getContentType());
        assertEquals(7L, saved.getFileSize());
        assertEquals("张三", saved.getUploadedBy());
        assertEquals("首批证据", saved.getNote());
        assertTrue(saved.getStoredName().endsWith("_证据清单.pdf"));
        assertTrue(Files.exists(tempDir.resolve(saved.getStoredName())));
    }

    @Test
    void 删除_移除元数据与物理文件() throws Exception {
        CaseFile file = caseFile(5L, 1L, "abcd1234_测试.pdf");
        Files.write(tempDir.resolve(file.getStoredName()), new byte[]{1, 2});
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(fileRepository.findById(5L)).thenReturn(Optional.of(file));

        service.delete(1L, 5L);

        verify(fileRepository).delete(file);
        assertFalse(Files.exists(tempDir.resolve(file.getStoredName())));
    }

    @Test
    void 跨案件_读取与删除拒绝() {
        CaseFile file = caseFile(5L, 2L, "abcd1234_测试.pdf");
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(fileRepository.findById(5L)).thenReturn(Optional.of(file));

        assertThrows(IllegalArgumentException.class, () -> service.requireFile(1L, 5L));
        assertThrows(IllegalArgumentException.class, () -> service.delete(1L, 5L));
        verify(fileRepository, never()).delete(any());
    }

    private static CaseInfo caseInfo(Long id) {
        CaseInfo info = new CaseInfo();
        info.setId(id);
        info.setCaseName("案件" + id);
        return info;
    }

    private static CaseFile caseFile(Long id, Long caseId, String storedName) {
        CaseFile file = new CaseFile();
        file.setId(id);
        file.setCaseId(caseId);
        file.setOriginalName("测试.pdf");
        file.setStoredName(storedName);
        file.setCategory("OTHER");
        return file;
    }
}
