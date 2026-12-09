package pbe.legacy;

/**
 * Shared base type for the bytecode-generated {@code pbe.legacy.PbeState} class holding
 * all per-account isolated game state fields on the single shared legacy ClassLoader.
 */
public class PbeStateBase {
    public final byte[] pbeInit;
    public final Object[] pbeLocks;

    protected PbeStateBase(int initCount, int lockCount) {
        this.pbeInit = new byte[initCount];
        this.pbeLocks = new Object[lockCount];
        for (int i = 0; i < lockCount; i++) {
            this.pbeLocks[i] = new Object();
        }
    }
}
