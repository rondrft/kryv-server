package kryv.server.account;

import java.util.List;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.passkey.WaysIn;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.RecentSignIn;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The account and its devices. */
@RestController
class AccountController {
    record Limits(int projects, int devices, long historyDays, long bytes, int records) {}

    record Account(
            UUID id,
            String login,
            List<String> providers,
            long recoveryCodes,
            String plan,
            Limits limits,
            Accounts.Usage used) {}

    record DeviceList(UUID current, List<Devices.Device> devices) {}

    record Name(String name) {}

    record Codes(List<String> codes) {
        @Override
        public String toString() {
            return "Codes[hidden]";
        }
    }

    private final Accounts accounts;
    private final Devices devices;
    private final WaysIn waysIn;

    AccountController(Accounts accounts, Devices devices, WaysIn waysIn) {
        this.accounts = accounts;
        this.devices = devices;
        this.waysIn = waysIn;
    }

    @GetMapping("/v1/account")
    Account account(Caller caller) {
        String name = accounts.planName(caller.account());
        Settings.Plan plan = accounts.plan(name);
        return new Account(
                caller.account(),
                accounts.loginName(caller.account()),
                accounts.providers(caller.account()),
                waysIn.recoveryCodes(caller.account()),
                name,
                new Limits(plan.projects(), plan.devices(), plan.history().toDays(), plan.bytes(), plan.records()),
                accounts.usage(caller.account()));
    }

    @RecentSignIn
    @DeleteMapping("/v1/account")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Caller caller) {
        accounts.delete(caller.account(), caller.device());
    }

    @GetMapping("/v1/devices")
    DeviceList list(Caller caller) {
        return new DeviceList(caller.device(), devices.list(caller.account()));
    }

    @PatchMapping("/v1/devices/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rename(Caller caller, @PathVariable UUID id, @RequestBody Name name) {
        devices.rename(caller.account(), id, Input.name(name.name()));
    }

    /** Needs a recent sign-in, so that a computer left unlocked cannot expel the others. */
    @RecentSignIn
    @DeleteMapping("/v1/devices/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(Caller caller, @PathVariable UUID id) {
        devices.revoke(caller.account(), caller.device(), id);
    }

    @RecentSignIn
    @PostMapping("/v1/recovery-codes")
    Codes createCodes(Caller caller) {
        return new Codes(waysIn.createCodes(caller.account(), caller.device()));
    }

    @RecentSignIn
    @DeleteMapping("/v1/providers/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeProvider(Caller caller, @PathVariable String name) {
        waysIn.removeProvider(caller.account(), caller.device(), name);
    }
}
