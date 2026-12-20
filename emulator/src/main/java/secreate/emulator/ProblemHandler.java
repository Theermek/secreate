package secreate.emulator;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ProblemHandler {

    @ExceptionHandler
    ResponseEntity<Problem> handle(ProblemException e) {
        return response(e.toProblem());
    }

    @ExceptionHandler({
        ServletRequestBindingException.class,
        MethodArgumentTypeMismatchException.class,
        HttpMediaTypeNotSupportedException.class
    })
    ResponseEntity<Problem> handleMalformed(Exception e) {
        // Текст исключения раскрыл бы внутренние имена классов.
        var detail =
                switch (e) {
                    case MethodArgumentTypeMismatchException mismatch ->
                            "Неверное значение параметра " + mismatch.getName();
                    case HttpMediaTypeNotSupportedException _ ->
                            "Тело должно быть в формате application/json";
                    default -> "Нет обязательного заголовка или параметра";
                };
        return response(ProblemException.malformed(detail).toProblem());
    }

    private static ResponseEntity<Problem> response(Problem problem) {
        return ResponseEntity.status(problem.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
