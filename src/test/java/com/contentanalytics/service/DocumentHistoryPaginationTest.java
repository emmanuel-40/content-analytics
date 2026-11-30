package com.contentanalytics.service;

import com.contentanalytics.dto.CursorPageResponseDto;
import com.contentanalytics.dto.DocumentHistoryRequestDto;
import com.contentanalytics.dto.DocumentListItemDto;
import com.contentanalytics.entity.Document;
import com.contentanalytics.entity.DocumentStatus;
import com.contentanalytics.repository.DocumentRepository;
import com.contentanalytics.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DocumentHistoryPaginationTest {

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

    private DocumentService documentService;
    private UUID userId;

    @BeforeEach
    void setUp() {
        documentService = new DocumentService(
                documentRepository, userRepository, storageService, jobQueue, creditService);
        userId = UUID.randomUUID();
    }

    @Test
    void usesOpaqueCursorForTheNextPageAndStopsWhenRowsRunOut() {
        LocalDateTime firstTime = LocalDateTime.of(2026, 11, 28, 10, 0);
        LocalDateTime secondTime = firstTime.minusMinutes(1);
        LocalDateTime thirdTime = firstTime.minusMinutes(2);

        Document first = document("first.txt", firstTime);
        Document second = document("second.txt", secondTime);
        Document third = document("third.txt", thirdTime);

        when(documentRepository.findHistory(
                eq(userId), eq(false), any(), eq(false), any(),
                eq(false), any(), eq(false), any(),
                eq(false), any(), eq(false), any(),
                eq(false), any(), any(), any(Pageable.class)))
                .thenReturn(List.of(first, second, third));

        CursorPageResponseDto<DocumentListItemDto> pageOne = documentService.listDocumentHistory(
                userId, DocumentHistoryRequestDto.builder().limit(2).build());

        assertThat(pageOne.getContent()).extracting(DocumentListItemDto::getFileName)
                .containsExactly("first.txt", "second.txt");
        assertThat(pageOne.isHasMore()).isTrue();
        assertThat(pageOne.getNextCursor()).isNotBlank();

        when(documentRepository.findHistory(
                eq(userId), eq(false), any(), eq(false), any(),
                eq(false), any(), eq(false), any(),
                eq(false), any(), eq(false), any(),
                eq(true), eq(secondTime), eq(second.getId()), any(Pageable.class)))
                .thenReturn(List.of(third));

        CursorPageResponseDto<DocumentListItemDto> pageTwo = documentService.listDocumentHistory(
                userId, DocumentHistoryRequestDto.builder()
                        .limit(2)
                        .cursor(pageOne.getNextCursor())
                        .build());

        assertThat(pageTwo.getContent()).extracting(DocumentListItemDto::getFileName)
                .containsExactly("third.txt");
        assertThat(pageTwo.isHasMore()).isFalse();
        assertThat(pageTwo.getNextCursor()).isNull();

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(documentRepository, times(2)).findHistory(
                eq(userId), anyBoolean(), any(), anyBoolean(), any(),
                anyBoolean(), any(), anyBoolean(), any(),
                anyBoolean(), any(), anyBoolean(), any(),
                anyBoolean(), any(), any(), pageable.capture());
        assertThat(pageable.getAllValues()).allSatisfy(
                value -> assertThat(value.getPageSize()).isEqualTo(3));
    }

    @Test
    void normalizesTextFiltersForTheHistoryQuery() {
        Document first = document("Quarterly Report.txt", LocalDateTime.of(2026, 11, 28, 10, 0));

        when(documentRepository.findHistory(
                eq(userId), eq(true), eq("%quarterly report%"), eq(false), any(),
                eq(false), any(), eq(true), eq("%billing%"),
                eq(false), any(), eq(false), any(),
                eq(false), any(), any(), any(Pageable.class)))
                .thenReturn(List.of(first));

        CursorPageResponseDto<DocumentListItemDto> page = documentService.listDocumentHistory(
                userId, DocumentHistoryRequestDto.builder()
                        .fileName("  Quarterly Report  ")
                        .topic("Billing")
                        .build());

        assertThat(page.getContent()).extracting(DocumentListItemDto::getFileName)
                .containsExactly("Quarterly Report.txt");
        verify(documentRepository).findHistory(
                eq(userId), eq(true), eq("%quarterly report%"), eq(false), any(),
                eq(false), any(), eq(true), eq("%billing%"),
                eq(false), any(), eq(false), any(),
                eq(false), any(), any(), any(Pageable.class));
    }

    @Test
    void rejectsMalformedCursor() {
        assertThatThrownBy(() -> documentService.listDocumentHistory(
                userId, DocumentHistoryRequestDto.builder().cursor("not-a-cursor!").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cursor");
    }

    private Document document(String fileName, LocalDateTime createdAt) {
        return Document.builder()
                .id(UUID.randomUUID())
                .fileName(fileName)
                .status(DocumentStatus.COMPLETED)
                .createdAt(createdAt)
                .build();
    }
}
