use gtk::{gio, glib, prelude::*};
use std::{cell::RefCell, rc::Rc};

const OBJECT_PATH: &str = "/org/mpris/MediaPlayer2";
const BUS_NAME: &str = "org.mpris.MediaPlayer2.hentai_park";

const XML: &str = r#"
<node>
  <interface name="org.mpris.MediaPlayer2">
    <method name="Raise"/>
    <method name="Quit"/>
    <property name="CanQuit" type="b" access="read"/>
    <property name="CanRaise" type="b" access="read"/>
    <property name="HasTrackList" type="b" access="read"/>
    <property name="Identity" type="s" access="read"/>
    <property name="DesktopEntry" type="s" access="read"/>
    <property name="SupportedUriSchemes" type="as" access="read"/>
    <property name="SupportedMimeTypes" type="as" access="read"/>
  </interface>
  <interface name="org.mpris.MediaPlayer2.Player">
    <method name="Next"/>
    <method name="Previous"/>
    <method name="Pause"/>
    <method name="PlayPause"/>
    <method name="Stop"/>
    <method name="Play"/>
    <method name="Seek">
      <arg name="Offset" type="x" direction="in"/>
    </method>
    <method name="SetPosition">
      <arg name="TrackId" type="o" direction="in"/>
      <arg name="Position" type="x" direction="in"/>
    </method>
    <property name="PlaybackStatus" type="s" access="read"/>
    <property name="LoopStatus" type="s" access="read"/>
    <property name="Rate" type="d" access="read"/>
    <property name="Shuffle" type="b" access="read"/>
    <property name="Metadata" type="a{sv}" access="read"/>
    <property name="Volume" type="d" access="read"/>
    <property name="Position" type="x" access="read"/>
    <property name="MinimumRate" type="d" access="read"/>
    <property name="MaximumRate" type="d" access="read"/>
    <property name="CanGoNext" type="b" access="read"/>
    <property name="CanGoPrevious" type="b" access="read"/>
    <property name="CanPlay" type="b" access="read"/>
    <property name="CanPause" type="b" access="read"/>
    <property name="CanSeek" type="b" access="read"/>
    <property name="CanControl" type="b" access="read"/>
  </interface>
</node>
"#;

#[derive(Clone)]
pub(super) struct Hooks {
    pub play: Rc<dyn Fn()>,
    pub pause: Rc<dyn Fn()>,
    pub play_pause: Rc<dyn Fn()>,
    pub stop: Rc<dyn Fn()>,
    pub next: Rc<dyn Fn()>,
    pub previous: Rc<dyn Fn()>,
    pub seek_relative: Rc<dyn Fn(i64)>,
    pub seek_absolute: Rc<dyn Fn(i64)>,
    pub playback_status: Rc<dyn Fn() -> String>,
    pub position: Rc<dyn Fn() -> i64>,
    pub metadata: Rc<dyn Fn() -> glib::Variant>,
    pub can_go_next: Rc<dyn Fn() -> bool>,
    pub can_go_previous: Rc<dyn Fn() -> bool>,
}

pub(super) struct Mpris {
    owner: Option<gio::OwnerId>,
    registrations: Rc<RefCell<Vec<(gio::DBusConnection, gio::RegistrationId)>>>,
}

impl Drop for Mpris {
    fn drop(&mut self) {
        for (connection, registration) in self.registrations.borrow_mut().drain(..) {
            let _ = connection.unregister_object(registration);
        }
        if let Some(owner) = self.owner.take() {
            gio::bus_unown_name(owner);
        }
    }
}

fn empty_reply(invocation: gio::DBusMethodInvocation) {
    invocation.return_value(Some(&().to_variant()));
}

fn unsupported(invocation: gio::DBusMethodInvocation, method: &str) {
    invocation.return_dbus_error(
        "org.mpris.MediaPlayer2.Error.NotSupported",
        &format!("{method} is not supported"),
    );
}

pub(super) fn start(hooks: Hooks) -> Option<Rc<Mpris>> {
    let node = gio::DBusNodeInfo::for_xml(XML).ok()?;
    let registrations = Rc::new(RefCell::new(Vec::new()));
    let registrations_for_owner = registrations.clone();
    let root = node.lookup_interface("org.mpris.MediaPlayer2")?.clone();
    let player = node
        .lookup_interface("org.mpris.MediaPlayer2.Player")?
        .clone();
    let root_for_owner = root.clone();
    let player_for_owner = player.clone();
    let hooks_for_owner = hooks.clone();
    let owner = gio::bus_own_name(
        gio::BusType::Session,
        BUS_NAME,
        gio::BusNameOwnerFlags::NONE,
        move |connection, _| {
            let root_hooks = hooks_for_owner.clone();
            let root_registration = connection
                .register_object(OBJECT_PATH, &root_for_owner)
                .method_call(move |_connection, _sender, _path, _interface, method, _params, invocation| {
                    match method {
                        "Raise" | "Quit" => empty_reply(invocation),
                        _ => unsupported(invocation, method),
                    }
                })
                .property(move |_connection, _sender, _path, _interface, property| {
                    match property {
                        "CanQuit" | "CanRaise" | "HasTrackList" => false.to_variant(),
                        "Identity" => "HentaiPark".to_variant(),
                        "DesktopEntry" => "hentai-park".to_variant(),
                        "SupportedUriSchemes" | "SupportedMimeTypes" => {
                            Vec::<String>::new().to_variant()
                        }
                        _ => false.to_variant(),
                    }
                })
                .build();
            if let Ok(registration) = root_registration {
                registrations_for_owner
                    .borrow_mut()
                    .push((connection.clone(), registration));
            }

            let player_hooks = root_hooks;
            let player_registration = connection
                .register_object(OBJECT_PATH, &player_for_owner)
                .method_call(move |_connection, _sender, _path, _interface, method, params, invocation| {
                    match method {
                        "Next" => (player_hooks.next)(),
                        "Previous" => (player_hooks.previous)(),
                        "Pause" => (player_hooks.pause)(),
                        "PlayPause" => (player_hooks.play_pause)(),
                        "Stop" => (player_hooks.stop)(),
                        "Play" => (player_hooks.play)(),
                        "Seek" => {
                            if let Some((offset,)) = params.get::<(i64,)>() {
                                (player_hooks.seek_relative)(offset);
                            } else {
                                return unsupported(invocation, method);
                            }
                        }
                        "SetPosition" => {
                            if let Some((_, position)) = params.get::<(glib::Variant, i64)>() {
                                (player_hooks.seek_absolute)(position);
                            } else {
                                return unsupported(invocation, method);
                            }
                        }
                        _ => return unsupported(invocation, method),
                    }
                    empty_reply(invocation);
                })
                .property(move |_connection, _sender, _path, _interface, property| {
                    match property {
                        "PlaybackStatus" => (player_hooks.playback_status)().to_variant(),
                        "LoopStatus" => "None".to_variant(),
                        "Rate" | "MinimumRate" | "MaximumRate" | "Volume" => 1.0_f64.to_variant(),
                        "Shuffle" => false.to_variant(),
                        "Metadata" => (player_hooks.metadata)(),
                        "Position" => (player_hooks.position)().to_variant(),
                        "CanGoNext" => (player_hooks.can_go_next)().to_variant(),
                        "CanGoPrevious" => (player_hooks.can_go_previous)().to_variant(),
                        "CanPlay" | "CanPause" | "CanSeek" | "CanControl" => true.to_variant(),
                        _ => false.to_variant(),
                    }
                })
                .build();
            if let Ok(registration) = player_registration {
                registrations_for_owner
                    .borrow_mut()
                    .push((connection, registration));
            }
        },
        |_connection, _| {},
        |_connection, _| {},
    );
    Some(Rc::new(Mpris {
        owner: Some(owner),
        registrations,
    }))
}
