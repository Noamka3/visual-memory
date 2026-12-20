package dev.visualmemory.aiservice;

/**
 * Status values used by the ai-service health contract. Any other value in a response is
 * rejected as invalid instead of being guessed.
 */
public enum ComponentStatus {
    UP,
    DOWN
}
