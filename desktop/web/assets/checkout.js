'use strict';

Object.assign(lines, {
    devices: 'M3 4h18v13H3zm6 17h6m-3-4v4',
    traffic: 'M7 3v15m-4-4 4 4 4-4m6 7V6m-4 4 4-4 4 4',
    calendar: 'M3 5h18v16H3zm0 5h18M8 3v4m8-4v4',
    bank: 'M3 6h18v13H3zm0 5h18m-15 4h4',
    crypto: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm0 4 4 6-4 6-4-6Z',
    stars: 'm12 2 3 6 7 1-5 5 1 7-6-3-6 3 1-7-5-5 7-1Z',
});

function rubles(units, rate) {
    const parts = /^(\d+)(?:\.(\d+))?(?:e([+-]?\d+))?$/i.exec(rate);
    if (!parts) return null;
    const fractional = parts[2] || '';
    const exponent = Number(parts[3] || 0) - fractional.length;
    if (!Number.isInteger(exponent) || Math.abs(exponent) > 24) return null;
    const numerator = BigInt(units) * BigInt(parts[1] + fractional) * 10n ** BigInt(Math.max(exponent, 0));
    const denominator = 10n ** BigInt(Math.max(-exponent, 0));
    let rounded = numerator / denominator;
    const remainder = numerator % denominator * 2n;
    if (remainder > denominator || (remainder === denominator && rounded % 2n !== 0n)) rounded++;
    const value = Number(rounded || 1n);
    return Number.isSafeInteger(value) ? value : null;
}

function checkoutOption(catalog, renew, devices, gb) {
    if (!catalog || !Number.isSafeInteger(gb) || gb < 0) return null;
    const group = renew ? 'renew' : 'addons';
    const options = catalog[group];
    const existing = options.find(row => row.devices === devices && row.gb === gb);
    if (existing) return existing;
    if (gb < 1 || gb > catalog.limits[group]) return null;

    const fixed = options.find(row => row.devices === devices && row.gb === 0);
    if (!fixed && (renew || devices !== 0)) return null;
    const prices = catalog.traffic_prices;
    let end = prices.findIndex(([limit], index) => index > 0 && limit >= gb);
    if (end < 0) end = prices.length - 1;
    if (end < 1) return null;
    const [lowGb, lowUnits] = prices[end - 1];
    const [highGb, highUnits] = prices[end];
    const units = (fixed?.units || 0) + lowUnits + Math.ceil((gb - lowGb) * (highUnits - lowUnits) / (highGb - lowGb));
    const rub = rubles(units, catalog.rub_rate);
    if (rub === null) return null;
    return {sku: [fixed?.sku, 'g' + gb].filter(Boolean).join('_'), rub, devices, gb, units};
}

function openCheckout(renew) {
    const dialog = $('#checkout');
    if (!dialog || dialog.open || !S.hasToken) return;
    let step = renew ? 'intro' : 'category';
    let category = '';
    let catalog = null;
    let devices = 0;
    let traffic = '0';
    let waiting = false;
    let loading = false;
    let error = '';
    let closed = false;
    const both = () => renew || category === 'both';
    const options = () => catalog?.[renew ? 'renew' : 'addons'] || [];
    const amount = () => traffic === '' ? null : Number(traffic);
    const choice = () => checkoutOption(catalog, renew, devices, amount());
    const deviceOptions = () => {
        const rows = options().filter(row => row.gb === 0);
        return category === 'both' && !renew ? [{devices: 0, rub: 0}, ...rows] : rows;
    };
    const deviceChoice = () => deviceOptions().find(row => row.devices === devices);
    const total = () => step === 'devices' ? choice()?.rub ?? deviceChoice()?.rub : choice()?.rub;
    const trafficMax = () => catalog?.limits?.[renew ? 'renew' : 'addons'] || 0;
    const button = (id, label, cls = 'pill') => '<button type="button" class="' + cls + '" id="' + id + '">' + tr(label) + '</button>';
    const row = (symbol, label) => '<div class="checkout-benefit">' + icon(symbol) + '<span>' + esc(label) + '</span></div>';
    const method = (id, symbol, label) => '<button type="button" id="' + id + '" class="checkout-method ' + symbol + '"><span class="checkout-icon">' + icon(symbol) + '</span>' + tr(label) + icon('chevron') + '</button>';

    dialog.onclose = () => { closed = true; };
    dialog.oncancel = event => {
        event.preventDefault();
        if (!waiting) back();
    };
    function go(next) {
        step = next;
        error = '';
        render();
    }
    function back() {
        if (step === 'intro' || step === 'category') dialog.close();
        else if (step === 'devices') go(renew ? 'intro' : 'category');
        else if (step === 'traffic') go(both() ? 'devices' : 'category');
        else go(both() || category === 'traffic' ? 'traffic' : 'devices');
    }
    function selectCategory(next) {
        category = next;
        devices = 0;
        traffic = '0';
        go(next === 'traffic' ? 'traffic' : 'devices');
    }
    async function load() {
        loading = true;
        error = '';
        render();
        try {
            const result = await api('checkout', {method: 'catalog'});
            if (!result.ok) throw Error(result.message || 'Не удалось загрузить цены');
            catalog = result;
        } catch (e) {
            error = e.message;
        } finally {
            loading = false;
            if (!closed) render();
        }
    }
    async function pay(method) {
        if (waiting) return;
        const selected = choice();
        if (method !== 'stars' && !selected) return;
        waiting = true;
        error = '';
        render();
        try {
            const result = await api('checkout', method === 'stars' ? {method}
                : {method, base: renew, sku: selected.sku, expected_rub: selected.rub});
            if (!result.ok) throw Error(result.message || 'Не удалось открыть оплату. Попробуйте позже.');
        } catch (e) {
            error = e.message;
        } finally {
            waiting = false;
            if (!closed) render();
        }
    }
    function syncTotal() {
        const result = total();
        const text = $('#checkout-total', dialog);
        if (text) text.textContent = result == null ? '—' : result + ' ₽';
        const next = $('#checkout-next', dialog);
        if (next) next.disabled = step === 'devices' ? !deviceChoice() : !choice();
    }
    function render() {
        const titles = {intro: 'Продлить подписку', category: 'Доп. пакеты', devices: 'Устройства', traffic: 'Трафик', payment: 'Оплата'};
        let content = '';
        if (step === 'intro') {
            content = '<div class="checkout-benefits">' + row('calendar', t('30 дней')) + row('traffic', t('500 ГБ')) +
                row('devices', t('5 устройств')) + '</div>' + button('checkout-start', 'Продлить', 'primary') +
                method('checkout-stars', 'stars', 'Продлить через Telegram Stars');
        } else if (step === 'category') {
            content = method('checkout-devices', 'devices', 'Устройства') + method('checkout-traffic', 'traffic', 'Трафик') +
                method('checkout-both', 'all', 'Устройства и трафик');
        } else if (step === 'devices') {
            const base = options().find(item => !item.sku)?.rub || 0;
            content = deviceOptions().map(item => {
                const label = item.devices < 0 ? t('∞ устройств') : item.devices === 0 ? t('Без пакета') :
                    item.devices === 1 ? t('+1 устройство') : '+' + item.devices + ' ' + t('устройств');
                const extra = Math.max(0, item.rub - base);
                return '<button type="button" class="checkout-option" data-devices="' + item.devices +
                    '" aria-pressed="' + (item.devices === devices) + '"><span>' + esc(label) +
                    '</span><strong>' + (extra ? '+' : '') + extra + ' ₽</strong></button>';
            }).join('');
        } else if (step === 'traffic' && trafficMax() > 0) {
            const max = Math.min(1000, trafficMax());
            content = '<input id="checkout-range" class="checkout-range" type="range" min="0" step="1" max="' + max +
                '" value="' + Math.min(max, amount() || 0) + '" aria-label="' + esc(t('Трафик (ГБ)')) + '"><label class="checkout-volume">' +
                tr('Трафик (ГБ)') + '<input id="checkout-gb" inputmode="numeric" maxlength="10" value="' + esc(traffic) + '"></label>';
        } else if (step === 'payment') {
            const selected = choice();
            if (selected) {
                const d = renew ? 5 : catalog.current_devices;
                const g = renew ? 500 : catalog.current_gb;
                content = '<div class="checkout-benefits">' + (renew ? row('calendar', t('30 дней')) : '') +
                    row('devices', t('Устройства') + ' · ' + (d === 0 || selected.devices < 0 ? '∞' : d + selected.devices)) +
                    row('traffic', t('Трафик') + ' · ' + (g === 0 ? '∞' : (g + selected.gb) + ' ' + t('ГБ'))) + '</div>';
            }
        }
        const picking = step === 'devices' || step === 'traffic';
        if (picking || step === 'payment') {
            if (loading) content += '<p class="muted" role="status">' + tr('Загрузка…') + '</p>';
            else if (!error && !content) content += '<p class="muted">' + tr('Этот вариант сейчас недоступен.') + '</p>';
            content += '<div class="checkout-total">' + tr('Итого') + '<strong id="checkout-total"></strong></div>';
            if (step === 'payment' && catalog?.methods.includes('sbp')) content += method('checkout-sbp', 'bank', 'СБП');
            if (step === 'payment' && catalog?.methods.includes('crypto')) content += method('checkout-crypto', 'crypto', 'Криптовалюта');
        }
        if (error && (picking || step === 'payment' || step === 'intro')) {
            content += '<p class="checkout-error" role="alert">' + esc(t(error)) + '</p>';
            if (!catalog || error === 'Цена изменилась. Обновите список.') content += button('checkout-retry', 'Обновить');
        }
        if (waiting) content += '<p class="muted" role="status">' + tr('Открываем оплату…') + '</p>';
        const footer = picking || step === 'payment'
            ? '<footer class="checkout-footer">' + button('checkout-back', 'Назад') +
                (picking ? button('checkout-next', 'Далее', 'primary') : '') + '</footer>' : '';
        dialog.innerHTML = '<header class="checkout-header"><h2 id="checkout-title">' + tr(titles[step]) + '</h2>' +
            '<button type="button" id="checkout-close" aria-label="' + esc(t('Закрыть')) + '">×</button></header>' +
            '<div class="checkout-content">' + content + '</div>' + footer;

        const bind = (id, fn, disabled = waiting) => {
            const control = $('#' + id, dialog);
            if (control) {
                control.onclick = fn;
                control.disabled = disabled;
            }
        };
        bind('checkout-close', () => dialog.close());
        bind('checkout-back', back);
        bind('checkout-start', () => go('devices'));
        bind('checkout-retry', load);
        bind('checkout-stars', () => pay('stars'));
        bind('checkout-sbp', () => pay('sbp'), waiting || !choice());
        bind('checkout-crypto', () => pay('crypto'), waiting || !choice());
        ['devices', 'traffic', 'both'].forEach(kind => bind('checkout-' + kind, () => selectCategory(kind)));
        bind('checkout-next', () => go(step === 'devices' && both() ? 'traffic' : 'payment'));
        $$('[data-devices]', dialog).forEach(item => item.onclick = () => {
            devices = Number(item.dataset.devices);
            $$('[data-devices]', dialog).forEach(row => row.setAttribute('aria-pressed', row === item));
            syncTotal();
        });
        const field = $('#checkout-gb', dialog), range = $('#checkout-range', dialog);
        if (field && range) {
            field.oninput = () => {
                field.value = traffic = field.value.replace(/\D/g, '').slice(0, 10);
                field.setAttribute('aria-invalid', amount() > trafficMax());
                range.value = Math.min(Number(range.max), amount() || 0);
                syncTotal();
            };
            range.oninput = () => {
                field.value = traffic = range.value;
                field.removeAttribute('aria-invalid');
                syncTotal();
            };
        }
        syncTotal();
    }

    render();
    dialog.showModal();
    load();
}
