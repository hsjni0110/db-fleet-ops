package com.dbfleetops.operation.task.dto;

public record TaskCredentialResponse(String username,String password,String serviceUsername,String servicePassword) {
    public TaskCredentialResponse(String username,String password) {this(username,password,null,null);}
}
