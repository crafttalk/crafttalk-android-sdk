package com.google.firebase.messaging;

import android.app.Activity;
import com.google.android.gms.tasks.OnCompleteListener;
import com.google.android.gms.tasks.OnFailureListener;
import com.google.android.gms.tasks.OnSuccessListener;
import com.google.android.gms.tasks.Task;
import java.util.concurrent.Executor;

/** JVM-only stand-in for the static Firebase entry point. Never packaged into Android builds. */
public final class FirebaseMessaging {
    private static final ThreadLocal<FirebaseMessaging> current = new ThreadLocal<>();
    private final Task<String> token;

    private FirebaseMessaging(String value, Exception failure) {
        token = new TokenTask(value, failure);
    }

    public static void install(String value, Exception failure) {
        current.set(new FirebaseMessaging(value, failure));
    }

    public static void clear() { current.remove(); }

    public static FirebaseMessaging getInstance() {
        FirebaseMessaging instance = current.get();
        if (instance == null) throw new AssertionError("Unexpected Firebase token request");
        return instance;
    }

    public Task<String> getToken() { return token; }

    private static final class TokenTask extends Task<String> {
        private final String value;
        private final Exception failure;

        TokenTask(String value, Exception failure) {
            this.value = value;
            this.failure = failure;
        }

        @Override public Task<String> addOnCompleteListener(OnCompleteListener<String> listener) {
            listener.onComplete(this);
            return this;
        }

        @Override public boolean isComplete() { return true; }
        @Override public boolean isSuccessful() { return failure == null; }
        @Override public boolean isCanceled() { return false; }
        @Override public Exception getException() { return failure; }
        @Override public String getResult() {
            if (failure != null) throw new AssertionError("Read result of failed token task");
            return value;
        }
        @Override public <X extends Throwable> String getResult(Class<X> type) throws X {
            if (type.isInstance(failure)) throw type.cast(failure);
            return getResult();
        }

        @Override public Task<String> addOnFailureListener(OnFailureListener l) { throw new AssertionError(); }
        @Override public Task<String> addOnFailureListener(Activity a, OnFailureListener l) { throw new AssertionError(); }
        @Override public Task<String> addOnFailureListener(Executor e, OnFailureListener l) { throw new AssertionError(); }
        @Override public Task<String> addOnSuccessListener(OnSuccessListener<? super String> l) { throw new AssertionError(); }
        @Override public Task<String> addOnSuccessListener(Activity a, OnSuccessListener<? super String> l) { throw new AssertionError(); }
        @Override public Task<String> addOnSuccessListener(Executor e, OnSuccessListener<? super String> l) { throw new AssertionError(); }
    }
}
