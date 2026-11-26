package com.fudan.csp.m2room.application;

/** 不把原始输入（尤其联系方式）放入异常消息。 */
public final class SubmissionInputException extends RuntimeException {
    public SubmissionInputException() { super("申请参数、日期或时长不符合要求"); }
}
