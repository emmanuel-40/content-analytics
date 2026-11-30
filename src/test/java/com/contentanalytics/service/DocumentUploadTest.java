package com.contentanalytics.service;

import com.contentanalytics.dto.DocumentUploadRequestDto;
import com.contentanalytics.entity.User;
import com.contentanalytics.exception.InsufficientCreditsException;
import com.contentanalytics.repository.DocumentRepository;
import com.contentanalytics.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DocumentUploadTest {

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private StorageService storageService;

    @Mock
    private JobQueue jobQueue;

    @Mock
    private CreditService creditService;

    @Mock
    private MultipartFile file;

    private DocumentService service;

    @BeforeEach
    void setUp() {
        service = new DocumentService(
                documentRepository, userRepository, storageService, jobQueue, creditService);
        ReflectionTestUtils.setField(service, "maxUploadSize", 10L * 1024 * 1024);
        ReflectionTestUtils.setField(service, "allowedFileTypes", "pdf,txt,docx,pptx");
    }

    @Test
    void deletesStoredFileWhenDocumentInsertFails() {
        UUID userId = UUID.randomUUID();
        String fileKey = userId + "/stored.docx";
        String officeMimeType =
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

        when(userRepository.findById(userId)).thenReturn(Optional.of(User.builder().id(userId).build()));
        when(creditService.hasAvailableCredits(userId, 1)).thenReturn(true);
        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn("report.docx");
        when(file.getSize()).thenReturn(1024L);
        when(file.getContentType()).thenReturn(officeMimeType);
        when(storageService.saveFile(file, userId)).thenReturn(fileKey);
        when(documentRepository.save(any(com.contentanalytics.entity.Document.class)))
                .thenThrow(new DataIntegrityViolationException("insert failed"));

        DocumentUploadRequestDto request = new DocumentUploadRequestDto(file, null);
        assertThrows(
                DataIntegrityViolationException.class,
                () -> service.uploadDocument(userId, request));

        verify(storageService).deleteFile(fileKey);
    }

    @Test
    void debitsCreditInsideUploadTransaction() {
        UUID userId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        String fileKey = userId + "/stored.pdf";

        stubValidPdfUpload(userId, fileKey, documentId);

        com.contentanalytics.dto.DocumentResponseDto response =
                service.uploadDocument(userId, new DocumentUploadRequestDto(file, null));

        assertEquals(documentId, response.getId());
        verify(creditService).consumeCreditsForUpload(userId, 1, documentId);
        verify(jobQueue).enqueueDocumentProcessing(documentId, userId);
    }

    @Test
    void deletesStoredFileWhenAuthoritativeDebitFails() {
        UUID userId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        String fileKey = userId + "/stored.pdf";

        stubValidPdfUpload(userId, fileKey, documentId);
        doThrow(new InsufficientCreditsException("lost the credit race"))
                .when(creditService).consumeCreditsForUpload(userId, 1, documentId);

        assertThrows(
                InsufficientCreditsException.class,
                () -> service.uploadDocument(userId, new DocumentUploadRequestDto(file, null)));

        verify(storageService).deleteFile(fileKey);
    }

    @Test
    void rejectsUploadWhenNoCreditsRemain() {
        UUID userId = UUID.randomUUID();

        when(userRepository.findById(userId)).thenReturn(Optional.of(User.builder().id(userId).build()));
        when(creditService.hasAvailableCredits(userId, 1)).thenReturn(false);
        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn("report.pdf");
        when(file.getSize()).thenReturn(1024L);

        DocumentUploadRequestDto request = new DocumentUploadRequestDto(file, null);
        assertThrows(
                InsufficientCreditsException.class,
                () -> service.uploadDocument(userId, request));

        verify(storageService, never()).saveFile(any(), any());
        verify(creditService, never()).consumeCreditsForUpload(any(), anyInt(), any());
    }

    private void stubValidPdfUpload(UUID userId, String fileKey, UUID documentId) {
        when(userRepository.findById(userId)).thenReturn(Optional.of(User.builder().id(userId).build()));
        when(creditService.hasAvailableCredits(userId, 1)).thenReturn(true);
        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn("report.pdf");
        when(file.getSize()).thenReturn(1024L);
        when(file.getContentType()).thenReturn("application/pdf");
        when(storageService.saveFile(file, userId)).thenReturn(fileKey);
        when(documentRepository.save(any(com.contentanalytics.entity.Document.class)))
                .thenAnswer(invocation -> {
                    com.contentanalytics.entity.Document document = invocation.getArgument(0);
                    ReflectionTestUtils.setField(document, "id", documentId);
                    return document;
                });
    }
}
