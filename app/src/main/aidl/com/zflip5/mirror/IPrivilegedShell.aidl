package com.zflip5.mirror;

interface IPrivilegedShell {
    String execute(String command);
    int getUid();
}