//! Privacy modes for the engine's traffic: direct, a SOCKS5 proxy, or an app-local WireGuard
//! tunnel. Outside direct mode the kill switch always applies: until the mode is verified, and
//! whenever a health check fails, nothing connects. Peers, trackers, the DHT, `.torrent`
//! downloads and torrent search all go through the mode.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use torrentplayer_net::{
    ConnectionState, ModeKind, NetworkConfig, NetworkMode, NetworkStatus, Secret, Socks5Config,
    WireGuardConfig,
};

use crate::stream::StreamError;

/// How the engine's traffic leaves the device.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum NetworkSetup {
    /// No VPN or proxy. A system VPN app, if connected, still applies.
    Direct,
    /// Through a SOCKS5 proxy, which also resolves host names.
    Socks5 {
        /// Host name or IP address.
        host: String,
        /// 1 to 65535.
        port: u16,
        /// Both or neither of these.
        username: Option<String>,
        /// Both or neither of these.
        password: Option<String>,
    },
    /// Through an app-local WireGuard tunnel.
    WireGuard {
        /// A `wg-quick` configuration, private key included.
        config: String,
    },
    /// Nothing connects until the setup changes, as when saved settings couldn't be read.
    Hold {
        /// A sentence the app can show.
        reason: String,
    },
}

/// Where the network mode stands, for Settings.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NetworkHealth {
    /// `direct`, `socks5` or `wireguard`.
    pub mode: String,
    /// `direct`, `connecting`, `connected`, `reconnecting`, `blocked`, `error` or `stopped`.
    pub state: String,
    /// What failed, in the states that block traffic.
    pub reason: Option<String>,
    /// The proxy or server, without secrets.
    pub endpoint: Option<String>,
    /// Connections are allowed now.
    pub traffic_allowed: bool,
    /// The kill switch is blocking traffic.
    pub kill_switch_engaged: bool,
}

/// A WireGuard configuration that parsed, without its secrets.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WireGuardCheck {
    /// The first server's address.
    pub endpoint: Option<String>,
    /// Lines that were accepted but ignored, such as script hooks.
    pub warnings: Vec<String>,
}

/// Checks a WireGuard configuration before it is saved.
///
/// # Errors
///
/// [`StreamError::Refused`] with what is wrong in it.
#[uniffi::export]
pub fn check_wireguard(config: String) -> Result<WireGuardCheck, StreamError> {
    let (parsed, warnings) = WireGuardConfig::parse(&config).map_err(|e| StreamError::Refused {
        reason: e.to_string(),
    })?;
    Ok(WireGuardCheck {
        endpoint: parsed.peers.first().map(|p| p.endpoint.clone()),
        warnings,
    })
}

/// The network manager's settings for `setup`. Bad settings hold all traffic rather than fall
/// back to direct.
pub(crate) fn config(setup: &NetworkSetup) -> NetworkConfig {
    let hold = |reason: String| NetworkConfig {
        hold: Some(reason),
        ..NetworkConfig::default()
    };
    let mode = match setup {
        NetworkSetup::Direct => NetworkMode::Direct,
        NetworkSetup::Socks5 {
            host,
            port,
            username,
            password,
        } => {
            let proxy = Socks5Config {
                host: host.clone(),
                port: *port,
                username: username.clone().filter(|u| !u.is_empty()),
                password: password.clone().filter(|p| !p.is_empty()).map(Secret::new),
                remote_dns: true,
                proxy_trackers: true,
                proxy_dht: true,
            };
            if let Err(error) = proxy.validate() {
                return hold(error.to_string());
            }
            NetworkMode::Socks5(proxy)
        }
        NetworkSetup::WireGuard { config } => match WireGuardConfig::parse(config) {
            Ok((parsed, _)) => NetworkMode::WireGuard(parsed),
            Err(error) => return hold(format!("The WireGuard configuration isn't valid: {error}")),
        },
        NetworkSetup::Hold { reason } => return hold(reason.clone()),
    };
    NetworkConfig {
        mode,
        ..NetworkConfig::default()
    }
}

pub(crate) fn health(status: &NetworkStatus) -> NetworkHealth {
    let (state, reason) = match &status.state {
        ConnectionState::Direct => ("direct", None),
        ConnectionState::Connecting => ("connecting", None),
        ConnectionState::Connected => ("connected", None),
        ConnectionState::Reconnecting { reason } => ("reconnecting", Some(reason.clone())),
        ConnectionState::Disconnected => ("stopped", None),
        ConnectionState::KillSwitchActive { reason } => ("blocked", Some(reason.clone())),
        ConnectionState::Error { reason } => ("error", Some(reason.clone())),
    };
    NetworkHealth {
        mode: match status.mode {
            ModeKind::Direct => "direct",
            ModeKind::Socks5 => "socks5",
            ModeKind::WireGuard => "wireguard",
        }
        .to_owned(),
        state: state.to_owned(),
        reason,
        endpoint: status.endpoint.clone(),
        traffic_allowed: status.traffic_allowed,
        kill_switch_engaged: status.kill_switch_engaged,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const WIREGUARD: &str = "[Interface]\nPrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=\nAddress = 10.0.0.2/32\n\n[Peer]\nPublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=\nEndpoint = 203.0.113.1:51820\nAllowedIPs = 0.0.0.0/0\n";

    #[test]
    fn bad_settings_hold_traffic_instead_of_going_direct() {
        let socks = config(&NetworkSetup::Socks5 {
            host: String::new(),
            port: 1080,
            username: None,
            password: None,
        });
        assert!(socks.hold.is_some());
        assert!(socks.is_protected());
        let wireguard = config(&NetworkSetup::WireGuard {
            config: "not a config".into(),
        });
        assert!(wireguard.is_protected());
        assert!(!config(&NetworkSetup::Direct).is_protected());
    }

    #[test]
    fn a_wireguard_config_is_checked_without_showing_its_keys() {
        let checked = check_wireguard(WIREGUARD.into()).unwrap();
        assert_eq!(checked.endpoint.as_deref(), Some("203.0.113.1:51820"));
        assert!(matches!(
            check_wireguard("[Peer]".into()),
            Err(StreamError::Refused { .. })
        ));
        let parsed = config(&NetworkSetup::WireGuard {
            config: WIREGUARD.into(),
        });
        assert!(parsed.hold.is_none());
        assert!(matches!(parsed.mode, NetworkMode::WireGuard(_)));
    }
}
