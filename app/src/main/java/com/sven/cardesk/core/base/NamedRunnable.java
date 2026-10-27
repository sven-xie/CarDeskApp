package com.sven.cardesk.core.base;

/**
 * @author fighter_lee
 * @date 2018/3/8
 */
public abstract class NamedRunnable implements Runnable {
    protected final String name;

    public NamedRunnable(String name) {
        this.name = name;
    }

    @Override
    public final void run() {
        String oldName = Thread.currentThread().getName();
        Thread.currentThread().setName(name);
        try {
            execute();
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            Thread.currentThread().setName(oldName);
            finished();
        }
    }

    protected abstract void execute() throws Exception;

    private void finished() {
        Dispatcher.with().finished(this);
    }
}