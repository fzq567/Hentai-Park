package uniffi.park_ffi
sealed class SourceFailure : Exception() {
    class Network : SourceFailure()
    class Connection : SourceFailure()
    class ReceiveTimeout : SourceFailure()
    class FirewallBlocked : SourceFailure()
    class Unavailable : SourceFailure()
    class Cancelled : SourceFailure()
    class Unsupported : SourceFailure()
    class Storage : SourceFailure()
    class LoginRequired : SourceFailure()
    class Configuration : SourceFailure()
    class ConfirmationRequired : SourceFailure()
    class Timeout : SourceFailure()
    class Parse : SourceFailure()
    class Dns : SourceFailure()
    class Limit : SourceFailure()
    class AccessDenied : SourceFailure()
}
