const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds
} = require('@firebase/rules-unit-testing');
const { doc, getDoc, setDoc, updateDoc, deleteDoc, serverTimestamp, Timestamp } = require('firebase/firestore');

const PROJECT_ID = 'gen-lang-client-0551419834';
const rules = fs.readFileSync('firestore.rules', 'utf8');

let testEnv;

test.before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: '127.0.0.1',
      port: 8085
    }
  });
});

test.after(async () => {
  await testEnv?.cleanup();
});

test.beforeEach(async () => {
  await testEnv.clearFirestore();
});

function validConfig(uid, overrides = {}) {
  return {
    userId: uid,
    smartAccountAddress: '0x1111111111111111111111111111111111111111',
    sweepDestination: '0x2222222222222222222222222222222222222222',
    expectedOwnerAddress: '',
    systemWalletAddress: '0x3333333333333333333333333333333333333333',
    fundingMode: 'system_wallet_self_funded',
    baseRpcUrl: 'https://mainnet.base.org',
    agentName: 'BaseAgent Node',
    agentDescription: 'Autonomous agent node',
    agentProvider: 'Operator',
    agentCardUrl: '',
    erc8004AgentId: '',
    mode: 'active_scan',
    shadowMode: false,
    killSwitch: false,
    sweepThresholdUsd: 15.0,
    gasCreditUsd: 0.0,
    scannerIntervalSec: 120,
    hasVaultBackup: true,
    createdAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
    ...overrides
  };
}

function validVaultEntry(uid, secretName = 'AGENT_OWNER_PRIVATE_KEY', overrides = {}) {
  return {
    userId: uid,
    secretName,
    ciphertextB64: 'YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=',
    saltB64: 'MTIzNDU2Nzg5MDEyMzQ1Ng==',
    ivB64: 'MTIzNDU2Nzg5MDEy',
    iterations: 120000,
    createdAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
    ...overrides
  };
}

test('unauthenticated users cannot read or write config or vault', async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(getDoc(doc(unauth, 'users/alice/config/main')));
  await assertFails(setDoc(doc(unauth, 'users/alice/config/main'), validConfig('alice')));
  await assertFails(getDoc(doc(unauth, 'users/alice/vault/AGENT_OWNER_PRIVATE_KEY')));
  await assertFails(setDoc(doc(unauth, 'users/alice/vault/AGENT_OWNER_PRIVATE_KEY'), validVaultEntry('alice')));
});

test('owner can create, read, partially update, and delete own config', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = doc(alice, 'users/alice/config/main');
  await assertSucceeds(setDoc(ref, validConfig('alice')));
  const snap = await assertSucceeds(getDoc(ref));
  assert.equal(snap.data().fundingMode, 'system_wallet_self_funded');
  await assertSucceeds(updateDoc(ref, {
    sweepDestination: '0x4444444444444444444444444444444444444444',
    fundingMode: 'paymaster_sponsored',
    updatedAt: serverTimestamp()
  }));
  await assertSucceeds(deleteDoc(ref));
});

test('cross-user access is strictly denied for config and vault', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const bob = testEnv.authenticatedContext('bob').firestore();
  await assertSucceeds(setDoc(doc(alice, 'users/alice/config/main'), validConfig('alice')));
  await assertSucceeds(setDoc(doc(alice, 'users/alice/vault/SYSTEM_WALLET_PRIVATE_KEY'), validVaultEntry('alice', 'SYSTEM_WALLET_PRIVATE_KEY')));

  await assertFails(getDoc(doc(bob, 'users/alice/config/main')));
  await assertFails(updateDoc(doc(bob, 'users/alice/config/main'), { mode: 'idle', updatedAt: serverTimestamp() }));
  await assertFails(getDoc(doc(bob, 'users/alice/vault/SYSTEM_WALLET_PRIVATE_KEY')));
  await assertFails(setDoc(doc(bob, 'users/alice/vault/BOUNTYBOOK_API_KEY'), validVaultEntry('alice', 'BOUNTYBOOK_API_KEY')));
});

test('rejects invalid fundingMode, extra id field, immutable createdAt change, oversized strings, and future timestamps', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = doc(alice, 'users/alice/config/main');

  await assertFails(setDoc(ref, validConfig('alice', { fundingMode: 'invalid_mode' })));
  await assertFails(setDoc(ref, validConfig('alice', { id: 'main' })));
  await assertFails(setDoc(ref, validConfig('alice', { agentDescription: 'x'.repeat(1001) })));
  await assertFails(setDoc(ref, validConfig('alice', { updatedAt: Timestamp.fromMillis(Date.now() + 3600_000) })));

  await assertSucceeds(setDoc(ref, validConfig('alice')));
  await assertFails(updateDoc(ref, { createdAt: Timestamp.fromMillis(1000), updatedAt: serverTimestamp() }));
  await assertFails(updateDoc(ref, { userId: 'bob', updatedAt: serverTimestamp() }));
});

test('vault enforces secretName matching docId, PBKDF2 floor, and immutable metadata', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = doc(alice, 'users/alice/vault/AGENT_OWNER_PRIVATE_KEY');

  await assertFails(setDoc(ref, validVaultEntry('alice', 'OTHER_KEY')));
  await assertFails(setDoc(ref, validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY', { iterations: 1000 })));
  await assertFails(setDoc(ref, validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY', { plaintext: 'leak' })));

  await assertSucceeds(setDoc(ref, validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY')));
  await assertSucceeds(updateDoc(ref, {
    ciphertextB64: 'bmV3Q2lwaGVydGV4dEZvclRlc3RpbmdPbmx5MTIz',
    updatedAt: serverTimestamp()
  }));
  await assertFails(updateDoc(ref, {
    secretName: 'OTHER_KEY',
    updatedAt: serverTimestamp()
  }));
  await assertSucceeds(deleteDoc(ref));
});
