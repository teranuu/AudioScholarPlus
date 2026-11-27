package edu.cit.audioscholar.service;

final class InvalidModelOutputException extends IllegalStateException {
	InvalidModelOutputException(String message) {
		super(message);
	}
}
