"""Constrain automatic development releases and private candidate flags."""
import argparse

DEVELOPMENT_BRANCH = 'dev'


def boolean(value):
    if value not in ('true', 'false'):
        raise ValueError('Candidate flags must be literal true or false')
    return value == 'true'


def validate(event_name, publish_release, immediate_quality_experiment, private_update_code,
             ref_type='', ref_name=''):
    flags = (immediate_quality_experiment, private_update_code)
    if type(publish_release) is not bool or any(type(flag) is not bool for flag in flags):
        raise ValueError('Candidate policy requires Boolean flags')
    if any(flags) and (event_name != 'workflow_dispatch' or publish_release):
        raise ValueError('Private options require a manual private signed build')
    if event_name == 'push':
        if ref_type not in ('branch', 'tag'):
            raise ValueError('Push publication requires the actual Git ref type')
        if ref_type == 'branch' and ref_name != DEVELOPMENT_BRANCH:
            raise ValueError('Automatic development releases require ' + DEVELOPMENT_BRANCH)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--event-name', required=True)
    parser.add_argument('--ref-type', default='')
    parser.add_argument('--ref-name', default='')
    parser.add_argument('--publish-release', required=True)
    parser.add_argument('--immediate-quality-experiment', required=True)
    # Keep the CLI spelling compatible with workflows that check out a different build ref.
    parser.add_argument('--replacement-lab-candidate', dest='private_update_code', required=True)
    args = parser.parse_args()
    try:
        validate(args.event_name, boolean(args.publish_release),
                 boolean(args.immediate_quality_experiment), boolean(args.private_update_code),
                 args.ref_type, args.ref_name)
    except ValueError as error:
        parser.error(str(error))
    print('Candidate publication policy verified.')


if __name__ == '__main__':
    main()
