package org.example.springaitest.handler;

import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.constant.MessageConstant;
import org.example.springaitest.exception.BaseException;
import org.example.springaitest.result.Result;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLIntegrityConstraintViolationException;

/**
 * 全局异常处理器，处理项目中抛出的业务异常
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    /**
     * 业务异常：由用户操作不当引起，属于"可预期"的情况。
     * 用 WARN 而不是 ERROR —— ERROR 应该留给真正需要人去排查的系统故障。
     * message 本来就是写给用户看的，可以原样返回。
     */
    @ExceptionHandler(BaseException.class)
    public Result<?> handleBusiness(BaseException ex) {
        log.warn("业务异常：{}", ex.getMessage());
        return Result.error(ex.getMessage());
    }

    /**
     * 路径不存在（Spring 6.1+ 抛 NoResourceFoundException）。
     * 返回真正的 404，而不是 200 + 错误体 —— 否则监控、网关、前端都没法按状态码区分。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<?>> handleNotFound(NoResourceFoundException ex) {
        log.warn("接口不存在：{}", ex.getResourcePath());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Result.error("接口不存在"));
    }

    /*
     * 处理sql异常（唯一索引冲突，例如用户名重复）
     * */
    @ExceptionHandler(SQLIntegrityConstraintViolationException.class)
    public Result<?> handleSql(SQLIntegrityConstraintViolationException ex) {

        String message = ex.getMessage();
        //Duplicate entry '1234' for key 'employee.idx_username'
        if (message != null && message.contains("Duplicate entry")) {
            String[] split = message.split(" ");
            String username = split.length > 2 ? split[2] : "该值";
            return Result.error(username + MessageConstant.ALREADY_EXIST);
        }
        return Result.error(MessageConstant.UNKNOWN_ERROR);
    }

    /**
     * 上传文件超过 Servlet 层限制（生产配置是 10MB；业务层另有 2MB 校验，由 BaseException 拦）
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Result<?> handleMaxUpload(MaxUploadSizeExceededException e) {
        return Result.error("文件太大，单个文件不能超过 10MB");
    }

    /**
     * 兜底：真正的系统异常（数据库连不上、第三方接口挂了、空指针……）。
     * 日志必须把异常对象 ex 一起传进去才有堆栈，否则线上只能看到一句话，无从定位。
     * 返回给前端的是一句通用提示，不暴露 SQL、类名、包路径等内部细节。
     */
    @ExceptionHandler(Exception.class)
    public Result<?> handleUnexpected(Exception ex) {
        log.error("未预期异常", ex);
        return Result.error("服务器繁忙，请稍后再试");
    }
}