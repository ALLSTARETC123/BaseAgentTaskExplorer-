const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds
} = require('@firebase/rules-unit-testing');

const PROJECT_ID = process.env.GCP_PROJECT || 'demo-no-project';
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
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    smartAccountAddress: '0x1111111111111111111111111111111111111111',
    sweepDestination: '0x2222222222222222222222222222222222222222',
    expectedOwnerAddress: '',
    systemWalletAddress: '0x3333333333333333333333333333333333333333',
    fundingMode: 'direct_eoa_signer',
    baseRpcUrl: 'https://mainnet.base.org',
    agentName: 'BaseAgent Node',
    agentDescription: 'Autonomous agent node',
    agentProvider: 'Operator',
    agentCardUrl: '',
    erc8004AgentId: '',
    mode: 'working',
    shadowMode: false,
    killSwitch: false,
    sweepThresholdUsd: 15.0,
    gasCreditUsd: 0.0,
    scannerIntervalSec: 120,
    hasVaultBackup: true,
    createdAt: now,
    updatedAt: now,
    ...overrides
  };
}

function validVaultEntry(uid, secretName = 'AGENT_OWNER_PRIVATE_KEY', overrides = {}) {
  const now = new Date(Date.now() - 1000);
  return {
    userId: uid,
    secretName,
    ciphertextB64: 'YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=',
    saltB64: 'MTIzNDU2Nzg5MDEyMzQ1Ng==',
    ivB64: 'MTIzNDU2Nzg5MDEy',
    iterations: 120000,
    createdAt: now,
    updatedAt: now,
    ...overrides
  };
}

test('unauthenticated users cannot read or write config or vault', async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauth.collection('users/alice/config').doc('main').get());
  await assertFails(unauth.collection('users/alice/config').doc('main').set(validConfig('alice')));
  await assertFails(unauth.collection('users/alice/vault').doc('AGENT_OWNER_PRIVATE_KEY').get());
  await assertFails(unauth.collection('users/alice/vault').doc('AGENT_OWNER_PRIVATE_KEY').set(validVaultEntry('alice')));
});

test('owner can create, read, partially update with direct_eoa_signer, and delete own config', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = alice.collection('users/alice/config').doc('main');
  await assertSucceeds(ref.set(validConfig('alice')));
  const snap = await assertSucceeds(ref.get());
  assert.equal(snap.data().fundingMode, 'direct_eoa_signer');
  await assertSucceeds(ref.update({
    sweepDestination: '0x4444444444444444444444444444444444444444',
    fundingMode: 'paymaster_sponsored',
    updatedAt: new Date(Date.now() - 500)
  }));
  await assertSucceeds(ref.update({
    fundingMode: 'system_wallet_self_funded',
    updatedAt: new Date(Date.now() - 250)
  }));
  await assertSucceeds(ref.delete());
});

test('cross-user access is strictly denied for config and vault', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const bob = testEnv.authenticatedContext('bob').firestore();
  await assertSucceeds(alice.collection('users/alice/config').doc('main').set(validConfig('alice')));
  await assertSucceeds(
    alice.collection('users/alice/vault').doc('SYSTEM_WALLET_PRIVATE_KEY').set(validVaultEntry('alice', 'SYSTEM_WALLET_PRIVATE_KEY'))
  );

  await assertFails(bob.collection('users/alice/config').doc('main').get());
  await assertFails(bob.collection('users/alice/config').doc('main').update({ mode: 'idle', updatedAt: new Date(Date.now() - 500) }));
  await assertFails(bob.collection('users/alice/vault').doc('SYSTEM_WALLET_PRIVATE_KEY').get());
  await assertFails(
    bob.collection('users/alice/vault').doc('BOUNTYBOOK_API_KEY').set(validVaultEntry('alice', 'BOUNTYBOOK_API_KEY'))
  );
});

test('rejects invalid fundingMode, extra id field, immutable createdAt change, oversized strings, and future timestamps', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = alice.collection('users/alice/config').doc('main');

  await assertFails(ref.set(validConfig('alice', { fundingMode: 'invalid_mode' })));
  await assertFails(ref.set(validConfig('alice', { id: 'main' })));
  await assertFails(ref.set(validConfig('alice', { agentDescription: 'x'.repeat(1001) })));
  await assertFails(ref.set(validConfig('alice', { updatedAt: new Date(Date.now() + 3600_000) })));

  await assertSucceeds(ref.set(validConfig('alice')));
  await assertFails(ref.update({ createdAt: new Date(1000), updatedAt: new Date(Date.now() - 500) }));
  await assertFails(ref.update({ userId: 'bob', updatedAt: new Date(Date.now() - 500) }));
});

test('vault enforces secretName matching docId, PBKDF2 floor, and immutable metadata', async () => {
  const alice = testEnv.authenticatedContext('alice').firestore();
  const ref = alice.collection('users/alice/vault').doc('AGENT_OWNER_PRIVATE_KEY');

  await assertFails(ref.set(validVaultEntry('alice', 'OTHER_KEY')));
  await assertFails(ref.set(validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY', { iterations: 1000 })));
  await assertFails(ref.set(validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY', { plaintext: 'leak' })));

  await assertSucceeds(ref.set(validVaultEntry('alice', 'AGENT_OWNER_PRIVATE_KEY')));
  await assertSucceeds(ref.update({
    ciphertextB64: 'bmV3Q2lwaGVydGV4dEZvclRlc3RpbmdPbmx5MTIz',
    updatedAt: new Date(Date.now() - 500)
  }));
  await assertFails(ref.update({
    secretName: 'OTHER_KEY',
    updatedAt: new Date(Date.now() - 500)
  }));
  await assertSucceeds(ref.delete());
});
