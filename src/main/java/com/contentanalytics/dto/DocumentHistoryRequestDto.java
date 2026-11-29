package com.contentanalytics.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Cursor-paginated document history request. The cursor is opaque to clients and must be
 * passed back unchanged to fetch the next page.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DocumentHistoryRequestDto {

    private String fileName;
    private String status;
    private String sentiment;
    private String topic;
    private LocalDateTime startDate;
    private LocalDateTime endDate;
    private String cursor;
    private Integer limit;
}
