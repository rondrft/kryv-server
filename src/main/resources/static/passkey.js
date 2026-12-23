"use strict";

const button = document.getElementById("passkey");
const message = document.getElementById("message");
const isAdding = "add" in button.dataset;
const ticket = location.hash.slice(1);
history.replaceState(null, "", location.pathname + location.search);

async function send(path, body) {
  const response = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!response.ok) throw new Error("refused");
  return response.status === 204 ? null : response.json();
}

async function add() {
  const options = await send("/v1/passkeys/options", { ticket });
  const publicKey = PublicKeyCredential.parseCreationOptionsFromJSON(options);
  const credential = await navigator.credentials.create({ publicKey });
  await send("/v1/passkeys/finish", { ticket, credential: JSON.stringify(credential) });
  button.hidden = true;
  message.textContent = "Done. You can close this page.";
}

async function signIn() {
  const response = await fetch("/v1/auth/passkey/options");
  if (!response.ok) throw new Error("refused");
  const publicKey = PublicKeyCredential.parseRequestOptionsFromJSON(await response.json());
  const credential = await navigator.credentials.get({ publicKey });
  const { next } = await send("/v1/auth/passkey", { credential: JSON.stringify(credential) });
  location.assign(next);
}

// Whoever sent the address chose the account, so the user has to see which one it is.
async function show() {
  const { user } = await send("/v1/passkeys/options", { ticket });
  message.textContent = `The passkey will open the account "${user.displayName}". Continue only if it is yours and you have just asked for this in Kryv.`;
  button.disabled = false;
}

if (isAdding) {
  button.disabled = true;
  show().catch(() => {
    message.textContent = "This page does not work any more. Go back to Kryv and start over.";
  });
}

button.addEventListener("click", async () => {
  button.disabled = true;
  try {
    await (isAdding ? add() : signIn());
  } catch {
    message.textContent = "That did not work. Try again, or go back to Kryv and start over.";
    button.disabled = false;
  }
});
