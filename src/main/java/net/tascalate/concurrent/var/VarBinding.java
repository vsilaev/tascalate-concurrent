/**
 * Copyright 2015-2026 Valery Silaev (http://vsilaev.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.tascalate.concurrent.var;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * An immutable pairing of a {@link ContextVar} with a captured value — a single-variable
 * context snapshot.
 * <p>
 * Instances are created via {@link #create(ContextVar, Object)} (a {@code null} variable
 * is replaced with the no-op {@link ContextVar#empty()}) and are used in two ways:
 * </p>
 * <ul>
 *   <li><b>Apply</b> — {@link #runWith(Runnable)}, {@link #supplyWith(Supplier)} and
 *       {@link #callWith(Callable)} execute code with the captured value bound to the
 *       variable, honoring the variable's strict/optimized propagation mode.</li>
 *   <li><b>Carry</b> — {@link #toRelay()} wraps this binding into a snapshot-flavored
 *       {@link ContextRelay} that reuses it for every contextual execution.</li>
 * </ul>
 * <p>
 * The {@code with*} methods return derived copies and never mutate this instance:
 * {@link #withStrictVar()} / {@link #withOptimizedVar()} switch the propagation mode while
 * keeping the captured value; {@link #withCurrentValue()} keeps the variable but re-reads
 * its current value (a snapshot refresh).
 * </p>
 *
 * @param <T> the type of the captured value
 * @see ContextRelay#snapshot()
 */
final class VarBinding<T> {

    /** The context variable (never {@code null}; the no-op empty variable when none was supplied). */
    final ContextVar<T> variable;

    /** The captured value applied to the variable when this binding is executed. */
    final T value;

    private VarBinding(ContextVar<T> variable, T value) {
        this.variable = null == variable ? ContextVar.empty() : variable;
        this.value = value;
    }

    /**
     * Wraps this binding into a snapshot-flavored relay that applies the captured value
     * to every contextual execution.
     *
     * @return a {@link ContextRelay} holding this binding
     */
    ContextRelay<T> toRelay() {
        return new ContextRelay.WithCapturedValue<>(this);
    }

    /**
     * Runs the code with the captured value bound to the variable; the variable's
     * propagation mode determines how pre-existing ambient values are treated.
     *
     * @param code the code to execute
     */
    void runWith(Runnable code) {
        variable.runWith(value, code);
    }

    /**
     * Executes the supplier with the captured value bound to the variable.
     *
     * @param code the code to execute
     * @param <V>  the result type
     * @return the result of the supplier
     */
    <V> V supplyWith(Supplier<V> code) {
        return variable.supplyWith(value, code);
    }

    /**
     * Executes the callable with the captured value bound to the variable.
     *
     * @param code the code to execute
     * @param <V>  the result type
     * @return the result of the callable
     * @throws Exception if the callable throws an exception
     */
    <V> V callWith(Callable<V> code) throws Exception {
        return variable.callWith(value, code);
    }

    /**
     * Returns a copy whose variable uses <b>optimized</b> propagation (apply, then clear,
     * without saving ambient values), keeping the captured value.
     *
     * @return an optimized-mode binding, or {@code this} if the variable is already optimized
     */
    VarBinding<T> withOptimizedVar() {
        ContextVar<T> optimizedVar = variable.optimized();
        if (optimizedVar == variable) {
            return this;
        } else {
            return new VarBinding<>(optimizedVar, value);
        }
    }

    /**
     * Returns a copy whose variable uses <b>strict</b> propagation (save ambient values,
     * apply, then restore), keeping the captured value.
     *
     * @return a strict-mode binding, or {@code this} if the variable is already strict
     */
    VarBinding<T> withStrictVar() {
        ContextVar<T> strictVar = variable.strict();
        if (strictVar == variable) {
            return this;
        } else {
            return new VarBinding<>(strictVar, value);
        }
    }

    /**
     * Returns a copy holding the variable's <em>current</em> value, re-read at the moment
     * of this call; the captured value of this instance is left untouched.
     *
     * @return a refreshed binding over the same variable
     */
    VarBinding<T> withCurrentValue() {
        return new VarBinding<>(variable, variable.get());
    }

    /**
     * Creates a binding of the given variable to the given value.
     *
     * @param contextVar    the context variable; {@code null} is replaced with {@link ContextVar#empty()}
     * @param capturedValue the value to capture
     * @param <T>           the type of the captured value
     * @return a new immutable binding
     */
    static <T> VarBinding<T> create(ContextVar<T> contextVar, T capturedValue) {
        return new VarBinding<>(contextVar, capturedValue);
    }
}