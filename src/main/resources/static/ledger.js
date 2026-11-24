const byId = id => document.getElementById(id);
const accountSelect = byId('history-account');
let session;
let page = 0;
let statementPage = 0;
let detailRequest = 0;
const retryKeys = new Map();
const formatter = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });

function notice(text, error = false) {
  const element = byId('feedback');
  element.textContent = text;
  element.toggleAttribute('data-error', error);
}

async function request(path, options = {}) {
  const headers = new Headers(options.headers);
  if (options.body) headers.set('Content-Type', 'application/json');
  if (options.method === 'POST') headers.set(session.csrfHeader, session.csrf);
  const response = await fetch(path, { ...options, headers });
  if (!response.ok || response.redirected) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || (response.redirected ? 'Session expired. Reload to sign in.' : 'Request failed (' + response.status + ').'));
  }
  return response.status === 204 ? null : response.json();
}

function money(value) {
  if (!/^\d{1,11}(\.\d{1,2})?$/.test(value)) throw new Error('Enter an amount with up to two decimal places.');
  const [whole, fraction = ''] = value.split('.');
  return Number(whole) * 100 + Number(fraction.padEnd(2, '0'));
}

function cell(row, content) {
  const element = row.insertCell();
  if (content instanceof Node) element.append(content);
  else element.textContent = content;
  return element;
}

function action(label, callback) {
  const button = document.createElement('button');
  button.textContent = label;
  button.onclick = async () => {
    button.disabled = true;
    try { await callback(); }
    catch (error) { notice(error.message, true); }
    finally { button.disabled = false; }
  };
  return button;
}

async function mutation(path, body, idempotent = false) {
  const serialized = body == null ? undefined : JSON.stringify(body);
  const identity = path + ':' + (serialized || '');
  if (idempotent && !retryKeys.has(identity)) retryKeys.set(identity, crypto.randomUUID());
  const headers = idempotent ? { 'Idempotency-Key': retryKeys.get(identity) } : {};
  const result = await request(path, { method: 'POST', headers, body: serialized });
  if (idempotent) retryKeys.delete(identity);
  return result;
}

async function loadAccounts() {
  const accounts = await request('/api/accounts');
  const list = byId('accounts');
  list.replaceChildren();
  for (const account of accounts) {
    const row = document.createElement('li');
    const balance = document.createElement('strong');
    balance.textContent = formatter.format(account.balanceMinor / 100);
    row.append(account.name, balance);
    list.append(row);
  }
  if (!accounts.length) list.textContent = 'Open a demo account to begin.';
  for (const select of [accountSelect, ...byId('transfer').querySelectorAll('select')]) {
    const previous = select.value;
    select.replaceChildren(...accounts.map(account => new Option(account.name, account.id)));
    if (accounts.some(account => account.id === previous)) select.value = previous;
  }
  await loadDetails();
}

async function loadDetails() {
  const id = accountSelect.value;
  const ticket = ++detailRequest;
  if (!id) return;
  const prefix = '/api/accounts/' + id;
  const [history, statements] = await Promise.all([
    request(prefix + '/history?offset=' + page * 20),
    request(prefix + '/statements?offset=' + statementPage * 50)
  ]);
  if (ticket !== detailRequest) return;
  const table = byId('history');
  table.replaceChildren();
  for (const entry of history) {
    const row = table.insertRow();
    cell(row, entry.posted_at);
    cell(row, entry.journal_kind);
    cell(row, formatter.format(entry.amount_minor / 100));
    const details = cell(row, entry.memo);
    const reference = document.createElement('small');
    reference.textContent = entry.journal_id;
    details.append(reference);
    const button = entry.journal_kind === 'TRANSFER' && session.username === 'operator'
      ? action('Reverse', async () => {
          if (!confirm('Post an offsetting reversal for this transfer?')) return;
          await mutation('/api/transfers/' + entry.journal_id + '/reverse', null, true);
          notice('Reversal posted.');
          await loadAccounts();
        })
      : '—';
    cell(row, button);
  }
  if (!history.length) cell(table.insertRow(), 'No entries on this page.').colSpan = 5;
  const reconciliation = byId('statements');
  reconciliation.replaceChildren();
  for (const line of statements) {
    const row = reconciliation.insertRow();
    cell(row, line.bookedOn);
    cell(row, line.externalId);
    cell(row, formatter.format(line.amountMinor / 100));
    cell(row, line.status);
    const review = cell(row, line.matchedJournal || '');
    for (const candidate of line.candidates) {
      const label = document.createElement('small');
      label.textContent = candidate.journalId + ' • ' + candidate.memo;
      review.append(label);
      if (session.username !== 'operator') continue;
      review.append(action('Confirm match', async () => {
        const reason = prompt('Enter the reason for matching this statement line.');
        if (!reason?.trim()) return;
        await mutation(prefix + '/statements/' + line.id + '/match', { journalId: candidate.journalId, reason });
        notice('Match recorded in the audit trail.');
        await loadDetails();
      }));
    }
  }
  if (!statements.length) cell(reconciliation.insertRow(), 'No statement records on this page.').colSpan = 5;
  byId('prev').disabled = page === 0;
  byId('next').disabled = history.length < 20;
  byId('statement-prev').disabled = statementPage === 0;
  byId('statement-next').disabled = statements.length < 50;
}

function onSubmit(id, callback) {
  const form = byId(id);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const button = form.querySelector('button');
    button.disabled = true;
    try { await callback(Object.fromEntries(new FormData(form))); }
    catch (error) { notice(error.message, true); }
    finally { button.disabled = false; }
  });
}

onSubmit('open', async values => {
  await mutation('/api/accounts', { name: values.name, openingMinor: money(values.amount) });
  notice('Account opened.');
  await loadAccounts();
});
onSubmit('transfer', async values => {
  const receipt = await mutation('/api/transfers', {
    from: values.from, to: values.to, amountMinor: money(values.amount), memo: values.memo
  }, true);
  notice('Transfer verified in ledger: ' + receipt.id);
  await loadAccounts();
});
onSubmit('import', async values => {
  if (!accountSelect.value) throw new Error('Choose an account before importing.');
  const receipt = await mutation('/api/accounts/' + accountSelect.value + '/statements', JSON.parse(values.rows));
  notice('Statement import complete. ' + receipt.inserted + ' new, ' + receipt.duplicates + ' already present.');
  await loadDetails();
});
const details = () => loadDetails().catch(error => notice(error.message, true));
accountSelect.onchange = () => { page = statementPage = 0; details(); };
byId('prev').onclick = () => { page--; details(); };
byId('next').onclick = () => { page++; details(); };
byId('statement-prev').onclick = () => { statementPage--; details(); };
byId('statement-next').onclick = () => { statementPage++; details(); };

(async () => {
  try {
    session = await request('/api/session');
    byId('identity').textContent = session.username;
    const csrf = document.createElement('input');
    csrf.type = 'hidden';
    csrf.name = '_csrf';
    csrf.value = session.csrf;
    byId('logout').append(csrf);
    if (session.username === 'operator') {
      document.querySelectorAll('.operator').forEach(element => { element.hidden = false; });
    }
    await loadAccounts();
  } catch (error) { notice(error.message, true); }
})();
