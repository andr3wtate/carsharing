package ru.carsharing.api;

public record ApiError(int status, String code, String message) {
}
