import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';
import { Extension } from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const IFACE_XML = `
<node>
  <interface name="org.thething.GnomeBridge">
    <method name="GetState">
      <arg type="s" direction="out" name="app_id"/>
      <arg type="s" direction="out" name="category"/>
      <arg type="i" direction="out" name="workspace_idx"/>
      <arg type="b" direction="out" name="fullscreen"/>
      <arg type="b" direction="out" name="screen_locked"/>
      <arg type="b" direction="out" name="user_idle"/>
    </method>
    <signal name="StateChanged">
      <arg type="s" name="app_id"/>
      <arg type="s" name="category"/>
      <arg type="i" name="workspace_idx"/>
      <arg type="b" name="fullscreen"/>
      <arg type="b" name="screen_locked"/>
      <arg type="b" name="user_idle"/>
    </signal>
  </interface>
</node>`;

function categorizeApp(appId) {
    const id = (appId || '').toLowerCase();
    if (/code|antigravity|cursor|jetbrains|idea|pycharm|zed|neovim|nvim|sublime|eclipse/.test(id)) {
        return 'ide';
    }
    if (/terminal|alacritty|kitty|wezterm|konsole|tilix|warp|gnome-terminal/.test(id)) {
        return 'terminal';
    }
    if (/chrome|firefox|brave|chromium|epiphany|vivaldi|edge/.test(id)) {
        return 'browser';
    }
    if (/teams|slack|discord|telegram|thunderbird|zoom|meet/.test(id)) {
        return 'comms';
    }
    if (/spotify|vlc|rhythmbox|totem|mpv/.test(id)) {
        return 'media';
    }
    return 'other';
}

export default class TheThingBridgeExtension extends Extension {
    enable() {
        this._signals = [];
        this._dbusImpl = Gio.DBusExportedObject.wrapJSObject(IFACE_XML, this);
        this._dbusImpl.export(Gio.DBus.session, '/org/thething/GnomeBridge');
        this._ownerId = Gio.bus_own_name(
            Gio.BusType.SESSION,
            'org.thething.GnomeBridge',
            Gio.BusNameOwnerFlags.NONE,
            null,
            null,
            null
        );

        this._idleMonitor = global.backend.get_core_idle_monitor();
        this._userIdle = false;
        this._idleWatchId = this._idleMonitor.add_idle_watch(120000, () => {
            this._userIdle = true;
            this._emitState();
        });
        this._activeWatchId = this._idleMonitor.add_user_active_watch(() => {
            this._userIdle = false;
            this._emitState();
        });

        this._connect(global.display, 'notify::focus-window', () => this._emitState());
        this._connect(global.workspace_manager, 'active-workspace-changed', () => this._emitState());
        this._connect(Main.screenShield, 'locked-changed', () => this._emitState());
    }

    disable() {
        for (const [obj, id] of this._signals) {
            try {
                obj.disconnect(id);
            } catch (_e) {}
        }
        this._signals = [];

        if (this._idleMonitor) {
            if (this._idleWatchId) this._idleMonitor.remove_watch(this._idleWatchId);
            if (this._activeWatchId) this._idleMonitor.remove_watch(this._activeWatchId);
        }
        if (this._dbusImpl) {
            this._dbusImpl.unexport();
            this._dbusImpl = null;
        }
        if (this._ownerId) {
            Gio.bus_unown_name(this._ownerId);
            this._ownerId = 0;
        }
    }

    _connect(obj, signal, cb) {
        if (!obj) return;
        const id = obj.connect(signal, cb);
        this._signals.push([obj, id]);
    }

    _snapshot() {
        const win = global.display.focus_window;
        let appId = '';
        let fullscreen = false;
        if (win) {
            const tracker = Shell.WindowTracker.get_default();
            const app = tracker.get_window_app(win);
            appId = app ? (app.get_id() || '') : (win.get_wm_class() || '');
            fullscreen = Boolean(win.is_fullscreen());
        }
        const category = categorizeApp(appId);
        const wsIdx = global.workspace_manager.get_active_workspace_index();
        const locked = Boolean(Main.screenShield && Main.screenShield.locked);
        return [appId, category, wsIdx, fullscreen, locked, Boolean(this._userIdle)];
    }

    _emitState() {
        if (!this._dbusImpl) return;
        const [appId, cat, wsIdx, fs, locked, idle] = this._snapshot();
        this._dbusImpl.emit_signal(
            'StateChanged',
            new GLib.Variant('(ssibbb)', [appId, cat, wsIdx, fs, locked, idle])
        );
    }

    GetState() {
        return this._snapshot();
    }
}
