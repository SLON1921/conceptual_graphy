package ru.conceptgraph.server;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import ru.conceptgraph.modules.aiandnlp.service.AnalysisService;

@RestControllerAdvice
class AnalysisErrors {
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail rejected(ResponseStatusException exception) {
        return exception.getBody();
    }

    @ExceptionHandler(AnalysisService.NoReadableDocumentsException.class)
    ProblemDetail unreadableDocument() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, "В файле нет извлекаемого текста");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ProblemDetail oversizedUpload() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "Файл или запрос превышает лимит");
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    ProblemDetail missingFile() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Требуется multipart-поле file");
    }

    @ExceptionHandler(MultipartException.class)
    ProblemDetail malformedUpload() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Некорректный multipart-запрос");
    }
}
