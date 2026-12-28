/*
 * app-launcher-console — 프레임워크 없이 하는 일은 이것뿐이다(DESIGN 9.7 "HTMX 쓰는 법"). 나머지 동작은 서버가 그린 HTML 과 hx-* 속성.
 *  1. 모든 htmx 요청에 CSRF 헤더를 싣는다.
 *  2. 서버의 HX-Trigger "toast" 를 Bootstrap 토스트로 보인다(글자는 textContent — HTML 로 해석하지 않는다).
 *  3. #modal 에 들어온 모달을 열고, "close-modal" 이벤트에 닫는다.
 *  4. 탭이 안 보이거나 메뉴·모달이 열려 있거나 그 안의 버튼이 요청 중이면 폴링을 멈추고, 다시 보이면 바로 한 번 읽는다.
 *  (덧붙여 로그를 따라갈 때 맨 아래로 내리고, 승인처럼 이름을 입력해야 하는 버튼은 맞게 입력해야 눌리게 한다.)
 * CSP 때문에 인라인 스크립트·hx-on 을 쓰지 않는다.
 */
(function () {
    'use strict';

    // 1. CSRF
    document.addEventListener('htmx:config:request', function (e) {
        var token = document.querySelector('meta[name="_csrf"]');
        var header = document.querySelector('meta[name="_csrf_header"]');
        var request = e.detail.ctx.request;
        if (token && header && token.content && request.method !== 'GET') {
            request.headers[header.content] = token.content;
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
    document.addEventListener('htmx:after:swap', function (e) {
        var target = e.detail.ctx.target;
        if (typeof target === 'string') target = document.querySelector(target);
        if (target && target.id === 'modal' && window.bootstrap) {
            var m = target.querySelector('.modal');
            if (m) {
                m.addEventListener('hidden.bs.modal', function () {
                    target.replaceChildren();
                    // 모달이 열려 있는 동안 멈췄던 폴링(그 사이의 "바뀌었다" 알림 포함)을 바로 한 번
                    if (window.htmx) window.htmx.trigger(document.body, 'visible-again');
                }, { once: true });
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

    // 4. 폴링 멈추기 — 안의 버튼이 요청 중(업데이트 확인은 35초까지)일 때 영역을 바꾸면 그 버튼이 사라져 결과 알림이 문서에 닿지 않는다
    function busy(elt) {
        return elt.querySelector('.dropdown-menu.show') || elt.querySelector('.htmx-request');
    }
    document.addEventListener('htmx:before:request', function (e) {
        var elt = e.detail.ctx.sourceElement;
        if (!elt || !elt.hasAttribute || !elt.hasAttribute('data-poll')) return;
        if (document.hidden || document.querySelector('#modal .modal.show')) {
            e.preventDefault();
        } else if (busy(elt)) {
            elt.setAttribute('data-poll-missed', '');     // 안의 요청이 끝나면 한 번 읽는다(아래)
            e.preventDefault();
        } else {
            elt.removeAttribute('data-poll-missed');
        }
    });
    // 안의 버튼 요청 때문에 건너뛴 폴링(그 버튼의 "바뀌었다" 알림 포함)은 요청이 끝나면 바로 한 번 한다
    document.addEventListener('htmx:finally:request', function (e) {
        var elt = e.detail.ctx.sourceElement;
        if (elt && elt.hasAttribute && elt.hasAttribute('data-poll')) return;
        var poll = elt && elt.closest ? elt.closest('[data-poll-missed]') : null;
        if (poll && window.htmx) {
            poll.removeAttribute('data-poll-missed');
            setTimeout(function () { window.htmx.trigger(document.body, 'visible-again'); }, 0);
        }
    });
    // 메뉴가 열리거나 버튼을 누르기 전에 나간 폴링의 응답이 그것을 지우지 않게
    document.addEventListener('htmx:before:swap', function (e) {
        var elt = e.detail.ctx.sourceElement;
        if (elt && elt.hasAttribute && elt.hasAttribute('data-poll') && busy(elt)) {
            e.preventDefault();
        }
        e.detail.tasks.forEach(function (task) {
            task.fragment.querySelectorAll('script').forEach(function (script) { script.remove(); });
        });
    });

    // 설정의 [기본값으로] — 칸을 비운다(비우면 기본값, 파일에서 그 줄을 지운다). 바뀜을 알려 즉시 검사가 돈다
    document.addEventListener('click', function (e) {
        var b = e.target && e.target.closest ? e.target.closest('[data-clear]') : null;
        if (!b) return;
        var f = document.getElementById(b.getAttribute('data-clear'));
        if (!f || f.disabled) return;
        f.value = '';
        f.dispatchEvent(new Event('change', { bubbles: true }));
    });

    // 입력이 정해진 글자와 같아야 눌리는 버튼(승인 — 앱 id 를 입력)
    document.addEventListener('input', function (e) {
        var input = e.target;
        if (!input || !input.hasAttribute || !input.hasAttribute('data-must-equal')) return;
        var form = input.closest('form');
        var button = form && form.querySelector('button[type="submit"]');
        if (button) button.disabled = input.value.trim() !== input.getAttribute('data-must-equal');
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
