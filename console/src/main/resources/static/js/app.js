/*
 * app-launcher-console — 프레임워크 없이 하는 일은 이것뿐이다(DESIGN 9.7 "HTMX 쓰는 법"). 나머지 동작은 서버가 그린 HTML 과 hx-* 속성.
 *  1. 모든 htmx 요청에 CSRF 헤더를 싣는다.
 *  2. 서버의 HX-Trigger "toast" 를 Bootstrap 토스트로 보인다(글자는 textContent — HTML 로 해석하지 않는다).
 *  3. #modal 에 들어온 모달을 열고, "close-modal" 이벤트에 닫는다.
 *  4. 탭이 안 보이거나 메뉴·모달이 열려 있으면 폴링을 멈추고, 다시 보이면 바로 한 번 읽는다.
 *  (덧붙여 로그를 따라갈 때 맨 아래로 내린다.)
 * CSP 때문에 인라인 스크립트·hx-on 을 쓰지 않는다.
 */
(function () {
    'use strict';

    // 1. CSRF
    document.addEventListener('htmx:configRequest', function (e) {
        var token = document.querySelector('meta[name="_csrf"]');
        var header = document.querySelector('meta[name="_csrf_header"]');
        if (token && header && token.content && e.detail.verb !== 'get') {
            e.detail.headers[header.content] = token.content;
        }
    });

    // 2. 토스트
    var LEVELS = ['success', 'info', 'warning', 'danger', 'primary', 'secondary'];
    document.addEventListener('toast', function (e) {
        var d = e.detail || {};
        var level = LEVELS.indexOf(d.level) >= 0 ? d.level : 'secondary';
        var box = document.getElementById('toasts');
        if (!box || !window.bootstrap) return;
        var el = document.createElement('div');
        el.className = 'toast align-items-center border-0 text-bg-' + level;
        el.setAttribute('role', level === 'danger' || level === 'warning' ? 'alert' : 'status');
        el.setAttribute('aria-live', level === 'danger' || level === 'warning' ? 'assertive' : 'polite');
        el.setAttribute('aria-atomic', 'true');
        var row = document.createElement('div');
        row.className = 'd-flex';
        var body = document.createElement('div');
        body.className = 'toast-body';
        body.textContent = String(d.message || '');
        var close = document.createElement('button');
        close.type = 'button';
        close.className = 'btn-close me-2 m-auto' + (level === 'warning' || level === 'info' ? '' : ' btn-close-white');
        close.setAttribute('data-bs-dismiss', 'toast');
        close.setAttribute('aria-label', '닫기');
        row.appendChild(body);
        row.appendChild(close);
        el.appendChild(row);
        box.appendChild(el);
        el.addEventListener('hidden.bs.toast', function () { el.remove(); });
        window.bootstrap.Toast.getOrCreateInstance(el, { delay: level === 'danger' ? 8000 : 4000 }).show();
    });

    // 3. 모달
    document.addEventListener('htmx:afterSwap', function (e) {
        var target = e.detail.target;
        if (target && target.id === 'modal' && window.bootstrap) {
            var m = target.querySelector('.modal');
            if (m) {
                m.addEventListener('hidden.bs.modal', function () { target.replaceChildren(); }, { once: true });
                window.bootstrap.Modal.getOrCreateInstance(m).show();
            }
        }
        // 로그를 따라갈 때는 맨 아래로
        if (target && target.id === 'log-body') {
            var log = document.getElementById('log-body');
            if (log) log.scrollTop = log.scrollHeight;
        }
    });
    document.addEventListener('close-modal', function () {
        var m = document.querySelector('#modal .modal');
        if (m && window.bootstrap) window.bootstrap.Modal.getOrCreateInstance(m).hide();
    });

    // 4. 폴링 멈추기
    document.addEventListener('htmx:beforeRequest', function (e) {
        var elt = e.detail.elt;
        if (!elt || !elt.hasAttribute || !elt.hasAttribute('data-poll')) return;
        if (document.hidden || elt.querySelector('.dropdown-menu.show') || document.querySelector('#modal .modal.show')) {
            e.preventDefault();
        }
    });
    // 메뉴가 열리기 전에 나간 폴링의 응답이 열린 메뉴를 지우지 않게
    document.addEventListener('htmx:beforeSwap', function (e) {
        var elt = e.detail.elt;
        if (elt && elt.hasAttribute && elt.hasAttribute('data-poll') && elt.querySelector('.dropdown-menu.show')) {
            e.detail.shouldSwap = false;
        }
    });
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden && window.htmx) window.htmx.trigger(document.body, 'visible-again');
    });

    // 처음 열었을 때 로그 맨 아래로
    document.addEventListener('DOMContentLoaded', function () {
        var log = document.getElementById('log-body');
        if (log) log.scrollTop = log.scrollHeight;
    });
})();
